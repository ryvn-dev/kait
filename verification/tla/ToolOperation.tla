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
(* Executing and uses up the approval, then the handler, then the         *)
(* recorded outcome.                                                       *)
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
(*   lives TTL ticks. Proposals and crashes are bounded by constants.     *)
(* - A read that is cancelled with its run, and a read found Executing by *)
(*   another process, end Cancelled; a write in either case is Unknown.   *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    ApprovalWriteCalls, \* call ids of write tools that need a person's approval
    PlainWriteCalls,    \* call ids of write tools that need no approval
    ReadCalls,          \* call ids of read tools
    Hashes,             \* argument hashes the model may propose for any call
    RefusedHash,        \* the argument hash the gate refuses for plain writes
    Procs,              \* runtime processes that may start or resume the run
    Approvers,          \* people who may try to decide an approval
    ApproverRule,       \* the approvers the required-approver rule accepts
    TTL,                \* clock ticks an approval lives
    MaxClock,           \* last value of the clock
    MaxCrashes,         \* crashes allowed in one behaviour
    MaxProposals,       \* calls the model may propose in one behaviour
    NoCall, NoHash, NoOne

Calls == ApprovalWriteCalls \cup PlainWriteCalls \cup ReadCalls

ASSUME
    /\ ApprovalWriteCalls \cap PlainWriteCalls = {}
    /\ ApprovalWriteCalls \cap ReadCalls = {}
    /\ PlainWriteCalls \cap ReadCalls = {}
    /\ RefusedHash \in Hashes
    /\ ApproverRule \subseteq Approvers
    /\ TTL \in Nat \ {0}
    /\ MaxClock \in Nat /\ MaxCrashes \in Nat /\ MaxProposals \in Nat
    /\ NoCall \notin Calls /\ NoHash \notin Hashes /\ NoOne \notin Approvers

(* The operation id is an injective encoding of the call identity. *)
OpOf(c) == c
Ops == {OpOf(c) : c \in Calls}

OpStates == {"Proposed", "Denied", "AwaitingApproval", "Rejected", "Expired",
             "Authorized", "Substituted", "Executing", "Confirmed", "Failed",
             "Unknown", "Cancelled"}
ApprovalStates == {"Pending", "Approved", "Denied", "Expired", "Used"}
Stages == {"idle", "create", "gate", "mw", "innermost", "dispatch", "record",
           "classify", "read"}

NeedsApproval(c) == c \in ApprovalWriteCalls
IsWrite(c) == c \in ApprovalWriteCalls \cup PlainWriteCalls
GateAllows(c, h) == ~(c \in PlainWriteCalls /\ h = RefusedHash)

NoOp == [st |-> "None", call |-> NoCall, args |-> NoHash, ran |-> NoHash]
NoApproval == [st |-> "None", hash |-> NoHash, rule |-> ApproverRule, exp |-> 0, by |-> NoOne]
NoCur == [call |-> NoCall, hash |-> NoHash]

VARIABLES
    clock,      \* the store's clock, the only clock for expiry
    op,         \* store: op[o] is the operation record (state, call, stored and executed arguments)
    appr,       \* store: appr[o] is the approval bound to operation o
    effects,    \* world: how many times the handler ran for each operation
    pc,         \* process memory: the stage each process is at
    cur,        \* process memory: the call and arguments a process is working on
    fresh,      \* process memory: TRUE while the store is unchanged since the process read it
    crashes,    \* crashes so far
    proposals,  \* model proposals so far
    execMoves,  \* history: how many times each operation was moved to Executing
    apprUses    \* history: how many times each approval was used

vars == <<clock, op, appr, effects, pc, cur, fresh, crashes, proposals, execMoves, apprUses>>

TypeOK ==
    /\ clock \in 0..MaxClock
    /\ op \in [Ops -> [st : OpStates \cup {"None"}, call : Calls \cup {NoCall},
                       args : Hashes \cup {NoHash}, ran : Hashes \cup {NoHash}]]
    /\ appr \in [Ops -> [st : ApprovalStates \cup {"None"}, hash : Hashes \cup {NoHash},
                         rule : {ApproverRule}, exp : 0..(MaxClock + TTL),
                         by : Approvers \cup {NoOne}]]
    /\ effects \in [Ops -> Nat]
    /\ pc \in [Procs -> Stages]
    /\ cur \in [Procs -> [call : Calls \cup {NoCall}, hash : Hashes \cup {NoHash}]]
    /\ fresh \in [Procs -> BOOLEAN]
    /\ crashes \in 0..MaxCrashes
    /\ proposals \in 0..MaxProposals
    /\ execMoves \in [Ops -> Nat]
    /\ apprUses \in [Ops -> Nat]

Init ==
    /\ clock = 0
    /\ op = [o \in Ops |-> NoOp]
    /\ appr = [o \in Ops |-> NoApproval]
    /\ effects = [o \in Ops |-> 0]
    /\ pc = [p \in Procs |-> "idle"]
    /\ cur = [p \in Procs |-> NoCur]
    /\ fresh = [p \in Procs |-> FALSE]
    /\ crashes = 0
    /\ proposals = 0
    /\ execMoves = [o \in Ops |-> 0]
    /\ apprUses = [o \in Ops |-> 0]

-----------------------------------------------------------------------------
(* The checks, one operator each. *)

CasOk(p) == fresh[p]                      \* the version this process read is still current
HashBound(a, h) == a.hash = h             \* the approval was given for these arguments
Unused(a) == a.st = "Approved"            \* approved and not yet used
Live(a) == clock < a.exp                  \* not expired on the store's clock
ApproverOk(x, a) == x \in a.rule          \* the rule accepts this approver
Permits(a, h) == Unused(a) /\ HashBound(a, h) /\ Live(a) /\ ApproverOk(a.by, a)
ReadBindingOk(r, h) == r.ran = h          \* a stored result is bound to the arguments it ran with

StartableStates == {"Authorized"}         \* the only state an operation moves to Executing from
GateStates == {"Proposed", "AwaitingApproval"} \cup StartableStates

(* What a process does next with call c and arguments h, given the store. *)
Stage(c, h) ==
    LET r == op[OpOf(c)] IN
    IF r.st = "None" THEN "create"
    ELSE IF r.st \in GateStates THEN "gate"
    ELSE IF r.st = "Executing" THEN "classify"
    ELSE IF r.st = "Confirmed" /\ ReadBindingOk(r, h) THEN "read"
    ELSE "idle"

GoTo(p, s) ==
    /\ pc' = [pc EXCEPT ![p] = s]
    /\ cur' = IF s = "idle" THEN [cur EXCEPT ![p] = NoCur] ELSE cur

(* p wrote the store: every other process's read is now stale. *)
AfterWrite(p, s) ==
    /\ GoTo(p, s)
    /\ fresh' = [q \in Procs |-> q = p /\ s # "idle"]

(* p did not write the store. *)
AfterRead(p, s) ==
    /\ GoTo(p, s)
    /\ fresh' = [fresh EXCEPT ![p] = @ /\ s # "idle"]

(* p reads the store and decides its next stage. *)
Begin(p, c, h) ==
    LET s == Stage(c, h) IN
    /\ pc' = [pc EXCEPT ![p] = s]
    /\ cur' = [cur EXCEPT ![p] = IF s = "idle" THEN NoCur ELSE [call |-> c, hash |-> h]]
    /\ fresh' = [fresh EXCEPT ![p] = s # "idle"]

-----------------------------------------------------------------------------
(* Actions. *)

(* The model proposes any call with any arguments, also a call id it used before. *)
Propose(p, c, h) ==
    /\ pc[p] = "idle"
    /\ proposals < MaxProposals
    /\ proposals' = proposals + 1
    /\ Begin(p, c, h)
    /\ UNCHANGED <<clock, op, appr, effects, crashes, execMoves, apprUses>>

(* A process resumes a recorded operation with the arguments stored with it. *)
Resume(p, o) ==
    /\ pc[p] = "idle"
    /\ op[o].st # "None"
    /\ Begin(p, op[o].call, op[o].args)
    /\ UNCHANGED <<clock, op, appr, effects, crashes, proposals, execMoves, apprUses>>

(* A compare-and-set would fail: read the store again and decide again. *)
Reload(p) ==
    /\ pc[p] \in {"create", "gate", "mw", "innermost", "classify"}
    /\ ~CasOk(p)
    /\ Begin(p, cur[p].call, cur[p].hash)
    /\ UNCHANGED <<clock, op, appr, effects, crashes, proposals, execMoves, apprUses>>

(* Record the proposal. *)
Create(p) ==
    LET c == cur[p].call
        h == cur[p].hash
    IN
    /\ pc[p] = "create"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(c)] = [st |-> "Proposed", call |-> c, args |-> h, ran |-> NoHash]]
    /\ AfterWrite(p, "gate")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>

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
    /\ UNCHANGED <<clock, effects, crashes, proposals, execMoves, apprUses>>
    /\ IF ~GateAllows(c, h) THEN
          /\ op' = [op EXCEPT ![o].st = "Denied"]
          /\ UNCHANGED appr
          /\ AfterWrite(p, "idle")
       ELSE IF r.st = "Proposed" THEN
          IF NeedsApproval(c) THEN
             \* the wait and the approval request in one write; the turn pauses
             /\ op' = [op EXCEPT ![o].st = "AwaitingApproval"]
             /\ appr' = [appr EXCEPT ![o] = [st |-> "Pending", hash |-> h, rule |-> ApproverRule,
                                             exp |-> clock + TTL, by |-> NoOne]]
             /\ AfterWrite(p, "idle")
          ELSE
             /\ op' = [op EXCEPT ![o].st = "Authorized"]
             /\ UNCHANGED appr
             /\ AfterWrite(p, "mw")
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
             /\ AfterWrite(p, "mw")
          ELSE
             \* still pending, or the approval does not cover these arguments
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "idle")
       ELSE
          \* authorised before: the approval is checked again
          IF ~NeedsApproval(c) THEN
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "mw")
          ELSE IF a.st = "Approved" /\ ~Live(a) THEN
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ AfterWrite(p, "idle")
          ELSE IF Permits(a, h) THEN
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "mw")
          ELSE
             /\ UNCHANGED <<op, appr>>
             /\ AfterRead(p, "idle")

(* Middleware answers without calling the handler. *)
Substitute(p) ==
    /\ pc[p] = "mw"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Substituted"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>

(* Middleware throws before the handler: nothing ran, the approval is untouched. *)
ThrowBeforeHandler(p) ==
    /\ pc[p] = "mw"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Failed"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>

(* Middleware calls the handler. *)
PassToHandler(p) ==
    /\ pc[p] = "mw"
    /\ AfterRead(p, "innermost")
    /\ UNCHANGED <<clock, op, appr, effects, crashes, proposals, execMoves, apprUses>>

(* The innermost handler: record Executing and use the approval, one versioned write. *)
StartExecuting(p) ==
    LET c == cur[p].call
        h == cur[p].hash
        o == OpOf(c)
        a == appr[o]
    IN
    /\ pc[p] = "innermost"
    /\ CasOk(p)
    /\ UNCHANGED <<clock, effects, crashes, proposals>>
    /\ IF NeedsApproval(c) /\ ~Permits(a, h) THEN
          IF a.st = "Approved" /\ ~Live(a) THEN
             \* the approval expired after the gate: nothing runs
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ UNCHANGED <<execMoves, apprUses>>
             /\ AfterWrite(p, "idle")
          ELSE
             /\ UNCHANGED <<op, appr, execMoves, apprUses>>
             /\ AfterRead(p, "idle")
       ELSE
          /\ op' = [op EXCEPT ![o].st = "Executing", ![o].ran = h]
          /\ appr' = IF NeedsApproval(c) THEN [appr EXCEPT ![o].st = "Used"] ELSE appr
          /\ execMoves' = [execMoves EXCEPT ![o] = @ + 1]
          /\ apprUses' = IF NeedsApproval(c) THEN [apprUses EXCEPT ![o] = @ + 1] ELSE apprUses
          /\ AfterWrite(p, "dispatch")

(* The handler runs: the tool's effect happens. *)
Dispatch(p) ==
    /\ pc[p] = "dispatch"
    /\ effects' = [effects EXCEPT ![OpOf(cur[p].call)] = @ + 1]
    /\ AfterRead(p, "record")
    /\ UNCHANGED <<clock, op, appr, crashes, proposals, execMoves, apprUses>>

Outcomes(c) == IF IsWrite(c) THEN {"Confirmed", "Failed", "Unknown"}
               ELSE {"Confirmed", "Failed", "Cancelled"}

(* Record the outcome the handler reported (Unknown: it timed out or was cancelled). *)
RecordOutcome(p) ==
    /\ pc[p] = "record"
    /\ CasOk(p)
    /\ \E out \in Outcomes(cur[p].call) :
          op' = [op EXCEPT ![OpOf(cur[p].call)].st = out]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>

(* The record write would fail: read again, carry on only while still Executing. *)
RecheckOwnership(p) ==
    /\ pc[p] = "record"
    /\ ~CasOk(p)
    /\ IF op[OpOf(cur[p].call)].st = "Executing"
       THEN /\ fresh' = [fresh EXCEPT ![p] = TRUE]
            /\ UNCHANGED <<pc, cur>>
       ELSE AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, effects, crashes, proposals, execMoves, apprUses>>

(* An operation found Executing by a process that did not start it. *)
Classify(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "classify"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![o].st = IF IsWrite(op[o].call) THEN "Unknown" ELSE "Cancelled"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>

(* Hand a stored Confirmed result to the model. *)
ReadResult(p) ==
    /\ pc[p] = "read"
    /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, effects, crashes, proposals, execMoves, apprUses>>

(* A crash loses the process's memory, never the store. *)
Crash(p) ==
    /\ pc[p] # "idle"
    /\ crashes < MaxCrashes
    /\ crashes' = crashes + 1
    /\ pc' = [pc EXCEPT ![p] = "idle"]
    /\ cur' = [cur EXCEPT ![p] = NoCur]
    /\ fresh' = [fresh EXCEPT ![p] = FALSE]
    /\ UNCHANGED <<clock, op, appr, effects, proposals, execMoves, apprUses>>

(* A person decides a pending approval. *)
Decide(x, o, v) ==
    /\ appr[o].st = "Pending"
    /\ Live(appr[o])
    /\ ApproverOk(x, appr[o])
    /\ appr' = [appr EXCEPT ![o].st = v, ![o].by = x]
    /\ UNCHANGED <<clock, op, effects, pc, cur, fresh, crashes, proposals, execMoves, apprUses>>

Tick ==
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ UNCHANGED <<op, appr, effects, pc, cur, fresh, crashes, proposals, execMoves, apprUses>>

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
          \/ RecordOutcome(p)
          \/ RecheckOwnership(p)
          \/ Classify(p)
          \/ ReadResult(p)
          \/ Crash(p)
    \/ \E x \in Approvers, o \in Ops, v \in {"Approved", "Denied"} : Decide(x, o, v)
    \/ Tick

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties. They use none of the check operators above, so a mutant that *)
(* changes a check is judged against the unchanged property.               *)

(* The process whose step is the handler call (only one process moves per step). *)
Dispatcher(p, o) ==
    /\ pc'[p] # pc[p]
    /\ cur[p].call \in Calls
    /\ OpOf(cur[p].call) = o

(* P1: the handler of a write runs only for arguments the gate allows, after Executing was recorded with them and, when the tool needs a person, after an approval for them was used. *)
EffectAllowed(o) ==
    \E p \in Procs :
        LET c == cur[p].call
            h == cur[p].hash
        IN
        /\ Dispatcher(p, o)
        /\ IsWrite(c) =>
              /\ GateAllows(c, h)
              /\ execMoves[o] >= 1
              /\ op[o].ran = h
              \* Unknown: another process may have recorded it meanwhile (finding F1)
              /\ op[o].st \in {"Executing", "Unknown"}
              /\ NeedsApproval(c) =>
                    /\ appr[o].st = "Used"
                    /\ appr[o].hash = h
                    /\ appr[o].by \in appr[o].rule
P1_EffectOnlyWhenAuthorized ==
    [][\A o \in Ops : effects'[o] > effects[o] => EffectAllowed(o)]_vars

(* P2: an approval authorises one operation once: never for other arguments, never twice, never after expiry, never decided by an approver the rule refuses. *)
P2_ApprovalOnceForItsBinding ==
    /\ [](\A o \in Ops :
            /\ apprUses[o] <= 1
            /\ appr[o].by # NoOne => appr[o].by \in appr[o].rule)
    /\ [][\A o \in Ops : apprUses'[o] > apprUses[o] =>
            /\ appr[o].st = "Approved"
            /\ appr[o].hash = op'[o].ran
            /\ clock < appr[o].exp]_vars

(* P3: a Confirmed write stays Confirmed and its handler never runs again. *)
P3_ConfirmedWriteNeverRunsAgain ==
    [][\A o \in Ops : (op[o].st = "Confirmed" /\ IsWrite(op[o].call)) =>
            (op'[o] = op[o] /\ effects'[o] = effects[o])]_vars

(* P4: an Unknown operation is never retried: it stays Unknown, is never moved to Executing again, and its handler never runs more often than it was moved to Executing. *)
P4_UnknownNeverRetried ==
    /\ [](\A o \in Ops : effects[o] <= execMoves[o])
    /\ [][\A o \in Ops : op[o].st = "Unknown" =>
            (op'[o] = op[o] /\ execMoves'[o] = execMoves[o])]_vars

(* P5: at most one process, at most once, moves an operation to Executing. *)
P5_OneMoveToExecuting == \A o \in Ops : execMoves[o] <= 1

(* P6: a middleware answer never stands for a handler run: Substituted means no effect and never Executing, and Confirmed means the handler ran. *)
P6_SubstitutedNeverRan ==
    \A o \in Ops :
        /\ op[o].st = "Substituted" => (effects[o] = 0 /\ execMoves[o] = 0)
        /\ op[o].st = "Confirmed" => effects[o] >= 1

(* P7: a process hands the model a stored result only if it is the result of that same call run with those same arguments. *)
P7_ResultReadOnlyUnderItsBinding ==
    \A p \in Procs : pc[p] = "read" =>
        LET r == op[OpOf(cur[p].call)] IN
        /\ r.st = "Confirmed"
        /\ r.call = cur[p].call
        /\ r.ran = cur[p].hash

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
(* Finding F1, checked by ToolOperationFindings.cfg, not by the main run.   *)
(* The design as written violates it: a process that finds an operation     *)
(* Executing records Unknown even when the process that wrote Executing is  *)
(* alive and has not called the handler yet; that handler call then lands.  *)

(* F1: no handler effect lands after the operation was recorded Unknown. *)
F1_NoEffectAfterUnknown ==
    [][\A o \in Ops : op[o].st = "Unknown" => effects'[o] = effects[o]]_vars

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
