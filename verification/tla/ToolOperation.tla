---------------------------- MODULE ToolOperation ----------------------------
(***************************************************************************)
(* One managed tool operation with human approval, as the 0.2 design      *)
(* describes it. This is the target design, not the current code.         *)
(*                                                                         *)
(* Actors: the model (proposes calls), up to two runtime processes that   *)
(* start or resume the run, the people who decide approvals, middleware,  *)
(* the tool handler, a versioned store and the store's clock.             *)
(*                                                                         *)
(* Order of one call, as designed: gate (allow and restrictions), then    *)
(* the approval when the tool needs a person, then the middleware chain,  *)
(* then, at the innermost handler, one versioned store write that records *)
(* Executing, uses up the approval and records an owner and a lease end   *)
(* on the store's clock; then the owner calls the handler, only while its *)
(* lease is live; then the recorded outcome. Another process that finds   *)
(* the operation Executing records Unknown only after the lease ended.    *)
(*                                                                         *)
(* Idealisations, each one a limit of what a result means:                *)
(* - Arguments are model values; an arguments hash is the value itself.   *)
(* - The gate is a fixed function of call and arguments: it refuses one   *)
(*   argument value of the plain write and allows everything else. A gate *)
(*   that changes its mind while a run waits is not modelled.             *)
(* - The run version is abstracted to one flag per process, "fresh": TRUE *)
(*   while nothing was written since the process last read the store. A   *)
(*   compare-and-set succeeds exactly when the version a process read is  *)
(*   still current, so the flag gives the same outcomes as a number.      *)
(*   Deciding an approval writes only the approval and does not move the  *)
(*   run version; the Executing write reads the approval's current state. *)
(* - The approver rule is a fixed set of accepted approvers.              *)
(* - One approval per operation.                                          *)
(* - Retries inside Executing, durable steps, events, streaming and the   *)
(*   paths that bypass the managed gate are not modelled.                 *)
(* - Time is a counter 0..MaxClock that only moves forward; an approval   *)
(*   lives TTL ticks and a lease LeaseTicks ticks. There is one clock:    *)
(*   clocks that disagree are not modelled. Proposals and crashes are     *)
(*   bounded by constants.                                                 *)
(* - The owner is recorded as the process. A crash loses the process's    *)
(*   memory, so a restarted process holds no lease; the history variable  *)
(*   owns tells the properties whether a caller is the same attempt that  *)
(*   recorded Executing.                                                   *)
(* - The record keeps the owner and the lease end only while the          *)
(*   operation is Executing: the write that moves it on releases them.    *)
(*   Nothing reads them outside Executing.                                 *)
(* - A handler call is two steps: the call, then its effect landing with  *)
(*   its result. Between them the clock may move and other processes act. *)
(*   The call is given the lease end as its deadline. The handler may     *)
(*   also time out, and its process may crash while it runs. Whether its  *)
(*   effect can still land then is assumption A1 or A2.                    *)
(* - A read that is cancelled with its run, and a read found Executing by *)
(*   another process after the lease ended, end Cancelled; a write in     *)
(*   either case is Unknown.                                               *)
(* - An approver of an editable call may approve it with other arguments. *)
(*   The approval keeps the requested arguments and records the approved  *)
(*   ones; a process that reads the approval runs the call with the       *)
(*   approved ones, which the gate is asked about again. The model never  *)
(*   proposes RefusedEditHash, and the gate refuses it for the editable   *)
(*   write, so only an approver's change can name it.                     *)
(* - The expiry sweep is the store's one compare-and-set write that       *)
(*   finishes the run when no operation is Executing and every approval   *)
(*   expired at least Grace ticks before. It is modelled without the      *)
(*   implementation's further condition that no process holds the run,    *)
(*   which only narrows when it may run. A finished run is never resumed  *)
(*   and its approvals are never decided.                                  *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    ApprovalWriteCalls, \* call ids of write tools that need a person's approval
    PlainWriteCalls,    \* call ids of write tools that need no approval
    ReadCalls,          \* call ids of read tools
    Hashes,             \* argument hashes the model may propose for any call
    RefusedHash,        \* the argument hash the gate refuses for plain writes
    EditableCalls,      \* call ids among ApprovalWriteCalls whose approver may change the arguments
    EditHashes,         \* argument hashes an approver may change an editable call's arguments to
    RefusedEditHash,    \* the argument hash the gate refuses for editable writes; never proposed
    Grace,              \* clock ticks after its last approval expired before the sweep may finish a run
    Procs,              \* runtime processes that may start or resume the run
    Approvers,          \* people who may try to decide an approval
    ApproverRule,       \* the approvers the required-approver rule accepts
    TTL,                \* clock ticks an approval lives
    LeaseTicks,         \* clock ticks the owner's lease on Executing lives
    MaxClock,           \* last value of the clock
    MaxCrashes,         \* crashes allowed in one behaviour
    MaxProposals,       \* calls the model may propose in one behaviour
    TimeoutWithinLease, \* assumption A1, see below
    CancelStopsHandler, \* assumption A2, see below
    NoCall, NoHash, NoOne, NoProc

(***************************************************************************)
(* Assumptions about the handler. They are constants so that no result    *)
(* depends on them silently: both are TRUE in ToolOperation.cfg and       *)
(* ToolOperationLarge.cfg, and each finding in findings/ sets one FALSE.  *)
(***************************************************************************)
(* A1 TimeoutWithinLease: the handler's timeout, counted from the call, ends before the owner's lease does on the store's clock, so a call still running when the lease ends has been cancelled. *)
(* A2 CancelStopsHandler: a handler that is cancelled, at its timeout or because its process crashed, has no effect afterwards. *)

Calls == ApprovalWriteCalls \cup PlainWriteCalls \cup ReadCalls

ASSUME
    /\ ApprovalWriteCalls \cap PlainWriteCalls = {}
    /\ ApprovalWriteCalls \cap ReadCalls = {}
    /\ PlainWriteCalls \cap ReadCalls = {}
    /\ RefusedHash \in Hashes
    /\ EditableCalls \subseteq ApprovalWriteCalls
    /\ Hashes \subseteq EditHashes
    /\ RefusedEditHash \in EditHashes \ Hashes
    /\ Grace \in Nat
    /\ ApproverRule \subseteq Approvers
    /\ TTL \in Nat \ {0}
    /\ LeaseTicks \in Nat \ {0}
    /\ MaxClock \in Nat /\ MaxCrashes \in Nat /\ MaxProposals \in Nat
    /\ TimeoutWithinLease \in BOOLEAN /\ CancelStopsHandler \in BOOLEAN
    /\ NoCall \notin Calls /\ NoHash \notin EditHashes /\ NoOne \notin Approvers
    /\ NoProc \notin Procs

(* The operation id is an injective encoding of the call identity. *)
OpOf(c) == c
Ops == {OpOf(c) : c \in Calls}

OpStates == {"Proposed", "Denied", "AwaitingApproval", "Rejected", "Expired",
             "Authorized", "Substituted", "Executing", "Confirmed", "Failed",
             "Unknown", "Cancelled"}
ApprovalStates == {"Pending", "Approved", "Denied", "Expired", "Used"}
Stages == {"idle", "create", "gate", "mw", "innermost", "dispatch", "wait",
           "record", "timedout", "classify", "read"}

NeedsApproval(c) == c \in ApprovalWriteCalls
IsWrite(c) == c \in ApprovalWriteCalls \cup PlainWriteCalls
GateAllows(c, h) ==
    /\ ~(c \in PlainWriteCalls /\ h = RefusedHash)
    /\ ~(c \in EditableCalls /\ h = RefusedEditHash)

NoOp == [st |-> "None", call |-> NoCall, args |-> NoHash, ran |-> NoHash,
         owner |-> NoProc, lease |-> 0]
NoApproval == [st |-> "None", hash |-> NoHash, auth |-> NoHash, rule |-> ApproverRule, exp |-> 0, by |-> NoOne]
NoCur == [call |-> NoCall, hash |-> NoHash, deadline |-> 0]

VARIABLES
    clock,      \* the store's clock, the only clock for expiry and leases
    op,         \* store: op[o] is the operation record (state, call, stored and executed arguments, owner, lease end)
    appr,       \* store: appr[o] is the approval bound to operation o
    effects,    \* world: how many handler effects landed for each operation
    calls,      \* world: how many times the handler was called for each operation
    orphans,    \* world: handler calls still in flight that no process waits for
    pc,         \* process memory: the stage each process is at
    cur,        \* process memory: the call and arguments a process is working on, and the deadline of its handler call
    fresh,      \* process memory: TRUE while the store is unchanged since the process read it
    gated,      \* history: the gate let the process's current call through in this attempt
    owns,       \* history: the process recorded Executing for its current call in this attempt
    crashes,    \* crashes so far
    proposals,  \* model proposals so far
    execMoves,  \* history: how many times each operation was moved to Executing
    apprUses,   \* history: how many times each approval was used
    decided,    \* history: the arguments the approver approved for each operation, NoHash before
    finished    \* store: the expiry sweep finished the run

vars == <<clock, op, appr, effects, calls, orphans, pc, cur, fresh, gated, owns,
          crashes, proposals, execMoves, apprUses, decided, finished>>

TypeOK ==
    /\ clock \in 0..MaxClock
    /\ op \in [Ops -> [st : OpStates \cup {"None"}, call : Calls \cup {NoCall},
                       args : EditHashes \cup {NoHash}, ran : EditHashes \cup {NoHash},
                       owner : Procs \cup {NoProc}, lease : 0..(MaxClock + LeaseTicks)]]
    /\ appr \in [Ops -> [st : ApprovalStates \cup {"None"}, hash : Hashes \cup {NoHash},
                         auth : EditHashes \cup {NoHash}, rule : {ApproverRule}, exp : 0..(MaxClock + TTL),
                         by : Approvers \cup {NoOne}]]
    /\ effects \in [Ops -> Nat]
    /\ calls \in [Ops -> Nat]
    /\ orphans \in [Ops -> Nat]
    /\ pc \in [Procs -> Stages]
    /\ cur \in [Procs -> [call : Calls \cup {NoCall}, hash : EditHashes \cup {NoHash},
                          deadline : 0..(MaxClock + LeaseTicks)]]
    /\ fresh \in [Procs -> BOOLEAN]
    /\ gated \in [Procs -> BOOLEAN]
    /\ owns \in [Procs -> BOOLEAN]
    /\ crashes \in 0..MaxCrashes
    /\ proposals \in 0..MaxProposals
    /\ execMoves \in [Ops -> Nat]
    /\ apprUses \in [Ops -> Nat]
    /\ decided \in [Ops -> EditHashes \cup {NoHash}]
    /\ finished \in BOOLEAN

Init ==
    /\ clock = 0
    /\ op = [o \in Ops |-> NoOp]
    /\ appr = [o \in Ops |-> NoApproval]
    /\ effects = [o \in Ops |-> 0]
    /\ calls = [o \in Ops |-> 0]
    /\ orphans = [o \in Ops |-> 0]
    /\ pc = [p \in Procs |-> "idle"]
    /\ cur = [p \in Procs |-> NoCur]
    /\ fresh = [p \in Procs |-> FALSE]
    /\ gated = [p \in Procs |-> FALSE]
    /\ owns = [p \in Procs |-> FALSE]
    /\ crashes = 0
    /\ proposals = 0
    /\ execMoves = [o \in Ops |-> 0]
    /\ apprUses = [o \in Ops |-> 0]
    /\ decided = [o \in Ops |-> NoHash]
    /\ finished = FALSE

-----------------------------------------------------------------------------
(* The checks, one operator each. *)

CasOk(p) == fresh[p]                      \* the version this process read is still current
HashBound(a, h) == a.auth = h             \* the approval authorises these arguments
Unused(a) == a.st = "Approved"            \* approved and not yet used
Live(a) == clock < a.exp                  \* not expired on the store's clock
ApproverOk(x, a) == x \in a.rule          \* the rule accepts this approver
Permits(a, h) == Unused(a) /\ HashBound(a, h) /\ Live(a) /\ ApproverOk(a.by, a)
ReadBindingOk(r, h) == r.ran = h          \* a stored result is bound to the arguments it ran with
OwnerOk(p, r) == r.owner = p              \* p is the owner recorded with Executing
LeaseHeld(r) == clock < r.lease           \* the owner calls the handler only while its lease is live
LeaseEnded(r) == r.lease <= clock         \* another process records Unknown only after the lease ended
MayEdit(o) == op[o].call \in EditableCalls \* the tool lets its approver change the arguments
RunArgs(a, h) == IF a.st \in {"Approved", "Used"} /\ a.hash = h THEN a.auth ELSE h \* a call runs with the arguments its approval authorises
GateArgs(a, h) == h                       \* the gate is asked about the arguments the call runs with
RunOpen == ~finished                      \* the run was not finished by the sweep
NotStarted(r) == r.st # "Executing"       \* the sweep finishes no run with an operation in flight
ExpiredFor(a) == a.exp + Grace <= clock   \* the approval expired at least Grace ticks ago

StartableStates == {"Authorized"}         \* the only state an operation moves to Executing from
GateStates == {"Proposed", "AwaitingApproval"} \cup StartableStates

(* A1 as a condition on the world, not a check of the design: while it holds, *)
(* p's handler call cannot land once its deadline, the lease end, has passed. *)
CallMayLand(p) == TimeoutWithinLease => clock < cur[p].deadline

(* The write that moves operation o on from Executing releases its lease. *)
Settle(o, s) == [op EXCEPT ![o].st = s, ![o].owner = NoProc, ![o].lease = 0]

(* What a process does next with call c and arguments h, given the store. *)
Stage(c, h) ==
    LET r == op[OpOf(c)] IN
    IF ~RunOpen THEN "idle"
    ELSE IF r.st = "None" THEN "create"
    ELSE IF r.st \in GateStates THEN "gate"
    ELSE IF r.st = "Executing" THEN "classify"
    ELSE IF r.st = "Confirmed" /\ ReadBindingOk(r, h) THEN "read"
    ELSE "idle"

(* p moves to stage s; g and e are the history of this attempt. Going idle *)
(* ends the attempt: the process forgets its call and the history is reset. *)
Moves(p, s, g, e) ==
    /\ pc' = [pc EXCEPT ![p] = s]
    /\ cur' = IF s = "idle" THEN [cur EXCEPT ![p] = NoCur] ELSE cur
    /\ gated' = [gated EXCEPT ![p] = g /\ s # "idle"]
    /\ owns' = [owns EXCEPT ![p] = e /\ s # "idle"]

GoTo(p, s) == Moves(p, s, gated[p], owns[p])

(* p wrote the store: every other process's read is now stale. *)
Wrote(p, s) == fresh' = [q \in Procs |-> q = p /\ s # "idle"]

(* p did not write the store. *)
Kept(p, s) == fresh' = [fresh EXCEPT ![p] = @ /\ s # "idle"]

AfterWrite(p, s) == GoTo(p, s) /\ Wrote(p, s)
AfterRead(p, s) == GoTo(p, s) /\ Kept(p, s)

(* The gate hands p's call on to middleware. *)
PassGate(p, wrote) ==
    /\ Moves(p, "mw", TRUE, owns[p])
    /\ IF wrote THEN Wrote(p, "mw") ELSE Kept(p, "mw")

(* p reads the store and decides its next stage: a new attempt. A call whose *)
(* approval was given for other arguments than its own carries those on.    *)
Begin(p, c, h0) ==
    LET h == RunArgs(appr[OpOf(c)], h0)
        s == Stage(c, h)
    IN
    /\ pc' = [pc EXCEPT ![p] = s]
    /\ cur' = [cur EXCEPT ![p] = IF s = "idle" THEN NoCur ELSE [NoCur EXCEPT !.call = c, !.hash = h]]
    /\ fresh' = [fresh EXCEPT ![p] = s # "idle"]
    /\ gated' = [gated EXCEPT ![p] = FALSE]
    /\ owns' = [owns EXCEPT ![p] = FALSE]

CancelledOutcome(c) == IF IsWrite(c) THEN "Unknown" ELSE "Cancelled"

-----------------------------------------------------------------------------
(* Actions. *)

(* The model proposes any call with any arguments, also a call id it used before. *)
Propose(p, c, h) ==
    /\ pc[p] = "idle"
    /\ proposals < MaxProposals
    /\ proposals' = proposals + 1
    /\ Begin(p, c, h)
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, execMoves, apprUses, decided, finished>>

(* A process resumes a recorded operation with the arguments stored with it. *)
Resume(p, o) ==
    /\ pc[p] = "idle"
    /\ op[o].st # "None"
    /\ Begin(p, op[o].call, op[o].args)
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* A compare-and-set would fail: read the store again and decide again. *)
Reload(p) ==
    /\ pc[p] \in {"create", "gate", "mw", "innermost", "classify"}
    /\ ~CasOk(p)
    /\ Begin(p, cur[p].call, cur[p].hash)
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* Record the proposal. *)
Create(p) ==
    LET c == cur[p].call
        h == cur[p].hash
    IN
    /\ pc[p] = "create"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(c)] = [NoOp EXCEPT !.st = "Proposed", !.call = c, !.args = h]]
    /\ AfterWrite(p, "gate")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* The gate, then the approval. Asked again on every resume. *)
Gate(p) ==
    LET c == cur[p].call
        h == cur[p].hash
        o == OpOf(c)
        r == op[o]
        a == appr[o]
    IN
    /\ pc[p] = "gate"
    /\ CasOk(p)
    /\ UNCHANGED <<clock, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>
    /\ IF ~GateAllows(c, GateArgs(a, h)) THEN
          /\ op' = [op EXCEPT ![o].st = "Denied"]
          /\ UNCHANGED appr
          /\ AfterWrite(p, "idle")
       ELSE IF r.st = "Proposed" THEN
          IF NeedsApproval(c) THEN
             \* the wait and the approval request in one write; the turn pauses
             /\ op' = [op EXCEPT ![o].st = "AwaitingApproval"]
             /\ appr' = [appr EXCEPT ![o] = [st |-> "Pending", hash |-> h, auth |-> h, rule |-> ApproverRule,
                                             exp |-> clock + TTL, by |-> NoOne]]
             /\ AfterWrite(p, "idle")
          ELSE
             /\ op' = [op EXCEPT ![o].st = "Authorized"]
             /\ UNCHANGED appr
             /\ PassGate(p, TRUE)
       ELSE IF r.st = "AwaitingApproval" THEN
          IF a.st = "Denied" THEN
             /\ op' = [op EXCEPT ![o].st = "Rejected"]
             /\ UNCHANGED appr
             /\ AfterWrite(p, "idle")
          ELSE IF a.st \in {"Pending", "Approved"} /\ ~Live(a) THEN
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ AfterWrite(p, "idle")
          ELSE IF Permits(a, h) THEN
             /\ op' = [op EXCEPT ![o].st = "Authorized"]
             /\ UNCHANGED appr
             /\ PassGate(p, TRUE)
          ELSE
             \* still pending, or the approval does not cover these arguments
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "idle")
       ELSE
          \* authorised before: the approval is checked again
          IF ~NeedsApproval(c) THEN
             /\ UNCHANGED <<op, appr>>
             /\ PassGate(p, FALSE)
          ELSE IF a.st = "Approved" /\ ~Live(a) THEN
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ AfterWrite(p, "idle")
          ELSE IF Permits(a, h) THEN
             /\ UNCHANGED <<op, appr>>
             /\ PassGate(p, FALSE)
          ELSE
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "idle")

(* Middleware answers without calling the handler. *)
Substitute(p) ==
    /\ pc[p] = "mw"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Substituted"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* Middleware throws before the handler: nothing ran, the approval is untouched. *)
ThrowBeforeHandler(p) ==
    /\ pc[p] = "mw"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Failed"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* Middleware calls the handler. *)
PassToHandler(p) ==
    /\ pc[p] = "mw"
    /\ AfterRead(p, "innermost")
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* The innermost handler: record Executing, use the approval and record the *)
(* owner and its lease end, in one versioned write.                         *)
StartExecuting(p) ==
    LET c == cur[p].call
        h == cur[p].hash
        o == OpOf(c)
        a == appr[o]
    IN
    /\ pc[p] = "innermost"
    /\ CasOk(p)
    /\ UNCHANGED <<clock, effects, calls, orphans, crashes, proposals, decided, finished>>
    /\ IF NeedsApproval(c) /\ ~Permits(a, h) THEN
          IF a.st = "Approved" /\ ~Live(a) THEN
             \* the approval expired after the gate: nothing runs
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ UNCHANGED <<execMoves, apprUses, decided, finished>>
             /\ AfterWrite(p, "idle")
          ELSE
             /\ UNCHANGED <<op, appr, execMoves, apprUses, decided, finished>>
             /\ AfterRead(p, "idle")
       ELSE
          /\ op' = [op EXCEPT ![o].st = "Executing", ![o].ran = h,
                              ![o].owner = p, ![o].lease = clock + LeaseTicks]
          /\ appr' = IF NeedsApproval(c) THEN [appr EXCEPT ![o].st = "Used"] ELSE appr
          /\ execMoves' = [execMoves EXCEPT ![o] = @ + 1]
          /\ apprUses' = IF NeedsApproval(c) THEN [apprUses EXCEPT ![o] = @ + 1] ELSE apprUses
          /\ Moves(p, "dispatch", gated[p], TRUE)
          /\ Wrote(p, "dispatch")

(* The owner calls the handler, only while its lease is live, with the lease *)
(* end as the call's deadline; otherwise it gives up.                        *)
Dispatch(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "dispatch"
    /\ IF OwnerOk(p, op[o]) /\ LeaseHeld(op[o])
       THEN /\ calls' = [calls EXCEPT ![o] = @ + 1]
            /\ pc' = [pc EXCEPT ![p] = "wait"]
            /\ cur' = [cur EXCEPT ![p].deadline = op[o].lease]
            /\ UNCHANGED <<fresh, gated, owns>>
       ELSE /\ UNCHANGED calls
            /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, effects, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* The handler's effect lands and its result comes back to the owner. *)
Land(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "wait"
    /\ CallMayLand(p)
    /\ effects' = [effects EXCEPT ![o] = @ + 1]
    /\ AfterRead(p, "record")
    /\ UNCHANGED <<clock, op, appr, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* The handler times out and is cancelled. Without A2 it may still land later. *)
Timeout(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "wait"
    /\ orphans' = IF CancelStopsHandler THEN orphans ELSE [orphans EXCEPT ![o] = @ + 1]
    /\ AfterRead(p, "timedout")
    /\ UNCHANGED <<clock, op, appr, effects, calls, crashes, proposals, execMoves, apprUses, decided, finished>>

(* A handler call that no process waits for any more lands. *)
OrphanLands(o) ==
    /\ orphans[o] > 0
    /\ orphans' = [orphans EXCEPT ![o] = @ - 1]
    /\ effects' = [effects EXCEPT ![o] = @ + 1]
    /\ UNCHANGED <<clock, op, appr, calls, pc, cur, fresh, gated, owns, crashes, proposals,
                   execMoves, apprUses, decided, finished>>

Outcomes(c) == IF IsWrite(c) THEN {"Confirmed", "Failed", "Unknown"}
               ELSE {"Confirmed", "Failed", "Cancelled"}

(* Record the outcome: the one the handler reported, or Unknown after a timeout. *)
RecordOutcome(p) ==
    LET c == cur[p].call IN
    /\ pc[p] \in {"record", "timedout"}
    /\ CasOk(p)
    /\ \E out \in IF pc[p] = "record" THEN Outcomes(c) ELSE {CancelledOutcome(c)} :
          op' = Settle(OpOf(c), out)
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* The record write would fail: read again, carry on only while still Executing. *)
RecheckOwnership(p) ==
    /\ pc[p] \in {"record", "timedout"}
    /\ ~CasOk(p)
    /\ IF op[OpOf(cur[p].call)].st = "Executing"
       THEN /\ fresh' = [fresh EXCEPT ![p] = TRUE]
            /\ UNCHANGED <<pc, cur, gated, owns>>
       ELSE AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* An operation found Executing by a process that did not start it: Unknown *)
(* once the owner's lease has ended; until then the call is left to its owner. *)
Classify(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "classify"
    /\ CasOk(p)
    /\ IF LeaseEnded(op[o])
       THEN /\ op' = Settle(o, CancelledOutcome(op[o].call))
            /\ AfterWrite(p, "idle")
       ELSE /\ UNCHANGED op
            /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* Hand a stored Confirmed result to the model. *)
ReadResult(p) ==
    /\ pc[p] = "read"
    /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

(* A crash loses the process's memory, never the store. A handler call in *)
(* flight is cancelled with it; without A2 it may still land later.        *)
Crash(p) ==
    /\ pc[p] # "idle"
    /\ crashes < MaxCrashes
    /\ crashes' = crashes + 1
    /\ orphans' = IF pc[p] = "wait" /\ ~CancelStopsHandler
                  THEN [orphans EXCEPT ![OpOf(cur[p].call)] = @ + 1]
                  ELSE orphans
    /\ pc' = [pc EXCEPT ![p] = "idle"]
    /\ cur' = [cur EXCEPT ![p] = NoCur]
    /\ fresh' = [fresh EXCEPT ![p] = FALSE]
    /\ gated' = [gated EXCEPT ![p] = FALSE]
    /\ owns' = [owns EXCEPT ![p] = FALSE]
    /\ UNCHANGED <<clock, op, appr, effects, calls, proposals, execMoves, apprUses, decided, finished>>

(* A person decides a pending approval of a run the sweep has not finished. *)
Decide(x, o, v) ==
    /\ RunOpen
    /\ appr[o].st = "Pending"
    /\ Live(appr[o])
    /\ ApproverOk(x, appr[o])
    /\ appr' = [appr EXCEPT ![o].st = v, ![o].by = x]
    /\ decided' = IF v = "Approved" THEN [decided EXCEPT ![o] = appr[o].hash] ELSE decided
    /\ UNCHANGED <<clock, op, effects, calls, orphans, pc, cur, fresh, gated, owns, crashes,
                   proposals, execMoves, apprUses, finished>>

(* A person approves an editable call with other arguments; the approval keeps *)
(* the requested ones and records the approved ones.                           *)
DecideEdit(x, o, e) ==
    /\ RunOpen
    /\ MayEdit(o)
    /\ appr[o].st = "Pending"
    /\ Live(appr[o])
    /\ ApproverOk(x, appr[o])
    /\ e # appr[o].hash
    /\ appr' = [appr EXCEPT ![o].st = "Approved", ![o].by = x, ![o].auth = e]
    /\ decided' = [decided EXCEPT ![o] = e]
    /\ UNCHANGED <<clock, op, effects, calls, orphans, pc, cur, fresh, gated, owns, crashes,
                   proposals, execMoves, apprUses, finished>>

(* The application's expiry sweep: one versioned write that finishes the run *)
(* while an operation waits for a person, none is Executing, and every       *)
(* approval expired at least Grace ticks ago.                                 *)
Sweep ==
    /\ ~finished
    /\ \E o \in Ops : op[o].st = "AwaitingApproval"
    /\ \A o \in Ops : NotStarted(op[o])
    /\ \A o \in Ops : appr[o].st # "None" => ExpiredFor(appr[o])
    /\ finished' = TRUE
    /\ fresh' = [q \in Procs |-> FALSE]
    /\ UNCHANGED <<clock, op, appr, effects, calls, orphans, pc, cur, gated, owns, crashes,
                   proposals, execMoves, apprUses, decided>>

Tick ==
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ UNCHANGED <<op, appr, effects, calls, orphans, pc, cur, fresh, gated, owns, crashes,
                   proposals, execMoves, apprUses, decided, finished>>

Next ==
    \/ \E p \in Procs :
          \/ \E c \in Calls, h \in Hashes : Propose(p, c, h)
          \/ \E o \in Ops : Resume(p, o)
          \/ Reload(p)
          \/ Create(p)
          \/ Gate(p)
          \/ Substitute(p)
          \/ ThrowBeforeHandler(p)
          \/ PassToHandler(p)
          \/ StartExecuting(p)
          \/ Dispatch(p)
          \/ Land(p)
          \/ Timeout(p)
          \/ RecordOutcome(p)
          \/ RecheckOwnership(p)
          \/ Classify(p)
          \/ ReadResult(p)
          \/ Crash(p)
    \/ \E o \in Ops : OrphanLands(o)
    \/ \E x \in Approvers, o \in Ops, v \in {"Approved", "Denied"} : Decide(x, o, v)
    \/ \E x \in Approvers, o \in Ops, e \in EditHashes : DecideEdit(x, o, e)
    \/ Sweep
    \/ Tick

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties. They use none of the check operators above, so a mutant that *)
(* changes a check is judged against the unchanged property.               *)

(* The process whose step this is, working on operation o (one process moves per step). *)
Mover(p, o) ==
    /\ pc'[p] # pc[p]
    /\ cur[p].call \in Calls
    /\ OpOf(cur[p].call) = o

(* P1: a handler is called only by the owner, in the attempt that recorded Executing with these arguments and while its lease is live; for a write, only for arguments the gate allows and, when the tool needs a person, after an approval for them was used. *)
CallAllowed(o) ==
    \E p \in Procs :
        LET c == cur[p].call
            h == cur[p].hash
        IN
        /\ Mover(p, o)
        /\ execMoves[o] >= 1
        /\ op[o].st = "Executing"
        /\ op[o].ran = h
        /\ op[o].owner = p
        /\ owns[p]
        /\ clock < op[o].lease
        /\ IsWrite(c) =>
              /\ GateAllows(c, h)
              /\ NeedsApproval(c) =>
                    /\ appr[o].st = "Used"
                    /\ appr[o].auth = h
                    /\ appr[o].by \in appr[o].rule
P1_HandlerOnlyWhenAuthorized ==
    [][\A o \in Ops : calls'[o] > calls[o] => CallAllowed(o)]_vars

(* P2: an approval authorises one operation once: never for other arguments, never twice, never after expiry, never decided by an approver the rule refuses. *)
P2_ApprovalOnceForItsBinding ==
    /\ [](\A o \in Ops :
            /\ apprUses[o] <= 1
            /\ appr[o].by # NoOne => appr[o].by \in appr[o].rule)
    /\ [][\A o \in Ops : apprUses'[o] > apprUses[o] =>
            /\ appr[o].st = "Approved"
            /\ appr[o].auth = op'[o].ran
            /\ clock < appr[o].exp]_vars

(* P3: a Confirmed write stays Confirmed and its handler is never called or lands again. *)
P3_ConfirmedWriteNeverRunsAgain ==
    [][\A o \in Ops : (op[o].st = "Confirmed" /\ IsWrite(op[o].call)) =>
            /\ op'[o] = op[o]
            /\ calls'[o] = calls[o]
            /\ effects'[o] = effects[o]]_vars

(* P4: an Unknown operation is never retried: it stays Unknown, is never moved to Executing again, and its handler is never called more often than it was moved to Executing. *)
P4_UnknownNeverRetried ==
    /\ [](\A o \in Ops : calls[o] <= execMoves[o])
    /\ [][\A o \in Ops : op[o].st = "Unknown" =>
            (op'[o] = op[o] /\ execMoves'[o] = execMoves[o])]_vars

(* P5: at most one process, at most once, moves an operation to Executing. *)
P5_OneMoveToExecuting == \A o \in Ops : execMoves[o] <= 1

(* P6: a middleware answer never stands for a handler run: Substituted means no call, no effect and never Executing, and Confirmed means an effect landed. *)
P6_SubstitutedNeverRan ==
    \A o \in Ops :
        /\ op[o].st = "Substituted" => (calls[o] = 0 /\ effects[o] = 0 /\ execMoves[o] = 0)
        /\ op[o].st = "Confirmed" => effects[o] >= 1

(* P7: a process hands the model a stored result only if it is the result of that same call run with those same arguments. *)
P7_ResultReadOnlyUnderItsBinding ==
    \A p \in Procs : pc[p] = "read" =>
        LET r == op[OpOf(cur[p].call)] IN
        /\ r.st = "Confirmed"
        /\ r.call = cur[p].call
        /\ r.ran = cur[p].hash

(* P8: no handler effect lands after the operation was recorded Unknown. *)
P8_NoEffectAfterUnknown ==
    [][\A o \in Ops : op[o].st = "Unknown" => effects'[o] = effects[o]]_vars

(* P9: no call gets an answer before the gate ran for it: a handler call, a middleware answer and a recorded Substituted, Failed or Confirmed come only from a process whose attempt passed the gate for that call and those arguments. *)
AnswerStates == {"Substituted", "Failed", "Confirmed"}
P9_NoAnswerBeforeGate ==
    [][\A o \in Ops :
          (\/ calls'[o] > calls[o]
           \/ op'[o].st # op[o].st /\ op'[o].st \in AnswerStates)
          => \E p \in Procs : Mover(p, o) /\ gated[p]]_vars

(* P10: an approval never authorises arguments other than the ones it recorded: a call that needs a person runs only with the arguments its approver approved, the requested ones or, for an editable call only, the ones the approver changed them to; and the requested arguments stay recorded. *)
P10_ApprovalAuthorisesOnlyItsRecordedArguments ==
    /\ [](\A o \in Ops : appr[o].auth # appr[o].hash =>
            /\ op[o].call \in EditableCalls
            /\ appr[o].by \in appr[o].rule)
    /\ [][\A o \in Ops :
            /\ (calls'[o] > calls[o] /\ NeedsApproval(op[o].call)) => op[o].ran = decided[o]
            /\ appr[o].st # "None" => appr'[o].hash = appr[o].hash]_vars

(* P11: the expiry sweep finishes a run only while no operation is Executing and every approval expired at least Grace ticks before, and after it no operation or approval changes and no handler is called. *)
P11_SweepEndsOnlyExpiredWaits ==
    /\ [][(~finished /\ finished') => \A o \in Ops :
            /\ op[o].st # "Executing"
            /\ appr[o].st # "None" => appr[o].exp + Grace <= clock]_vars
    /\ [][finished => \A o \in Ops :
            /\ op'[o] = op[o]
            /\ appr'[o] = appr[o]
            /\ calls'[o] = calls[o]]_vars

(* Every change of an operation's state is an edge of the design's transition table. *)
Edges == {<<"None", "Proposed">>,
          <<"Proposed", "Denied">>, <<"Proposed", "AwaitingApproval">>, <<"Proposed", "Authorized">>,
          <<"AwaitingApproval", "Denied">>, <<"AwaitingApproval", "Rejected">>,
          <<"AwaitingApproval", "Expired">>, <<"AwaitingApproval", "Authorized">>,
          <<"Authorized", "Denied">>, <<"Authorized", "Expired">>, <<"Authorized", "Substituted">>,
          <<"Authorized", "Failed">>, <<"Authorized", "Executing">>,
          <<"Executing", "Confirmed">>, <<"Executing", "Failed">>,
          <<"Executing", "Unknown">>, <<"Executing", "Cancelled">>}
TransitionsFollowTable ==
    [][\A o \in Ops : op'[o].st # op[o].st => <<op[o].st, op'[o].st>> \in Edges]_vars

-----------------------------------------------------------------------------
(* Reachability witnesses. TLC must report each of these as violated: a    *)
(* violation is a behaviour that reaches the state, so the properties above *)
(* are not passing because nothing happens.                                *)

(* The happy path: a write that needs a person is approved, runs once and is Confirmed. *)
HappyPath ==
    \E c \in ApprovalWriteCalls :
        /\ op[OpOf(c)].st = "Confirmed"
        /\ appr[OpOf(c)].st = "Used"
        /\ effects[OpOf(c)] = 1
NoHappyPath == ~HappyPath

(* An approver changed an editable call's arguments, and the call ran once with them and is Confirmed. *)
NoEditedRun ==
    ~\E c \in EditableCalls :
        /\ op[OpOf(c)].st = "Confirmed"
        /\ appr[OpOf(c)].auth # appr[OpOf(c)].hash
        /\ effects[OpOf(c)] = 1

(* An approver changed an editable call's arguments to ones the gate refuses, and the call was Denied. *)
NoEditRefused ==
    ~\E c \in EditableCalls :
        /\ op[OpOf(c)].st = "Denied"
        /\ appr[OpOf(c)].st = "Approved"
        /\ appr[OpOf(c)].auth = RefusedEditHash

(* The expiry sweep finished the run. *)
NoSweep == ~finished

(* The hazard of P8: the operation is recorded Unknown while its owner's handler call is still in flight. *)
NoUnknownWhileCallInFlight ==
    ~\E p \in Procs : pc[p] = "wait" /\ op[OpOf(cur[p].call)].st = "Unknown"

NeverIn(s) == \A o \in Ops : op[o].st # s
Never_Proposed == NeverIn("Proposed")
Never_Denied == NeverIn("Denied")
Never_AwaitingApproval == NeverIn("AwaitingApproval")
Never_Rejected == NeverIn("Rejected")
Never_Expired == NeverIn("Expired")
Never_Authorized == NeverIn("Authorized")
Never_Substituted == NeverIn("Substituted")
Never_Executing == NeverIn("Executing")
Never_Confirmed == NeverIn("Confirmed")
Never_Failed == NeverIn("Failed")
Never_Unknown == NeverIn("Unknown")
Never_Cancelled == NeverIn("Cancelled")
=============================================================================
