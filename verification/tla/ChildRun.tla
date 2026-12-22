------------------------------ MODULE ChildRun ------------------------------
(***************************************************************************)
(* One delegation of the 0.2 design: a root run hands one task to a child *)
(* run, whose writes each need a person's approval. It extends what        *)
(* DurableStep.tla checks for one run under a run lease to a run whose     *)
(* writes also depend on the lease of the run above it.                   *)
(*                                                                         *)
(* Actors: workers (processes that take the root's lease, then the        *)
(* child's, and run both), a person who decides an approval through the   *)
(* root, a store with one lease row per run, and the store's clock.       *)
(*                                                                         *)
(* Order of one delegation, as designed: the worker holds the root's      *)
(* lease; it saves the link to the child, whose id is derived from the    *)
(* call's place; it takes the child's lease; it creates the child and     *)
(* then records in the root that it did; the child counts each model      *)
(* attempt before it sends it, asks a person before each write, starts    *)
(* the write under its approval and enters it once; it finishes with its  *)
(* receipt in one write; the root saves the receipt's text as the call's  *)
(* result and then finishes. A child approval pauses both runs: the root  *)
(* shows it under an alias, and a decision goes through that alias.       *)
(*                                                                         *)
(* Before the child asks its model, starts a write, saves its state or    *)
(* finishes, the worker checks the root's lease. The check and the write  *)
(* that follows are two steps, since they concern two runs: the root's    *)
(* lease may end between them, and one write already checked may still    *)
(* land. Everything else the child writes (an approval request, the       *)
(* outcome of a write it entered) needs only the child's own lease.       *)
(*                                                                         *)
(* Idealisations, each one a limit of what a result means:                *)
(* - Every store write checks its own run's lease and lands as one step.  *)
(*   The compare-and-set on the run version is left out: DurableStep.tla  *)
(*   has it, and here only a lease holder writes.                         *)
(* - One level: a root and its child. Deeper trees repeat the same steps, *)
(*   with the lease of every run above checked in turn.                   *)
(* - The child id is a value; that it is a hash of the root's id and the  *)
(*   call's place, the same in every worker, is what DerivedId says.      *)
(* - Saving an attempt's count and sending the request are one step: a    *)
(*   crash between them counts an attempt that was not sent, which the    *)
(*   properties allow.                                                     *)
(* - An approval does not expire, is never rejected and is bound to its   *)
(*   write alone; ToolOperation.tla has the rest.                         *)
(* - External effects are not state: the properties count entries into a  *)
(*   write's handler, which the runtime controls, never effects.          *)
(* - A crash loses the worker's memory, never the store; its leases stay  *)
(*   until they expire. One clock, the store's, only moves forward.       *)
(* - Bounds disable transitions beyond them; stuttering is allowed. No    *)
(*   progress (liveness) is claimed.                                       *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Workers,      \* processes that may run the delegation
    Root,         \* the root run
    Ids,          \* ids a child run could have
    DerivedId,    \* the id derived from the call's place
    Calls,        \* how many writes the child's model asks for, one per step
    Texts,        \* answers the child's model may end with
    TTL,          \* clock ticks a lease lives after an acquire or a renewal
    MaxClock,     \* last value of the clock
    MaxGen,       \* last lease epoch of each run
    MaxCrashes,   \* crashes allowed in one behaviour
    MaxAttempts,  \* model attempts the child may send
    NoWorker, NoId, NoText

ASSUME
    /\ DerivedId \in Ids /\ Root \notin Ids
    /\ Calls \in Nat \ {0} /\ TTL \in Nat \ {0}
    /\ MaxClock \in Nat /\ MaxGen \in Nat /\ MaxCrashes \in Nat /\ MaxAttempts \in Nat
    /\ NoWorker \notin Workers /\ NoId \notin Ids /\ NoText \notin Texts

Runs == {Root} \cup Ids
RootStates == {"calls", "linked", "settled", "finished"}
ChildStates == {"absent", "model", "tools", "finished"}
Stages == {"idle", "root", "child", "asked", "started", "entered"}
InChild == {"child", "asked", "started", "entered"}

VARIABLES
    clock,      \* the store's clock
    lease,      \* store: each run's lease row: current epoch, holder (NoWorker when free) and end
    root,       \* store: the root's phase, its link, whether it recorded the child as created, the write its alias
                \*   names (0 for none), the call's result and the child attempts it counted
    child,      \* store: each child's phase, the write its model asks for next, the attempts it counted and its receipt
    appr,       \* store: the approval of each write of each child
    write,      \* store: the step record of each write of each child
    holds,      \* worker memory: the runs whose lease the worker believes it holds
    pc,         \* worker memory: where the worker is
    checked,    \* worker memory: the root's lease was checked since the worker's last guarded write
    crashes,    \* crashes so far
    sent,       \* world: model attempts sent for each child
    entries,    \* world: how many times each write's handler was entered
    late,       \* history: guarded child writes a worker made since it last held the root's live lease
    unapproved, \* history: a write was started without the approval requested for it
    crashedBefore, \* history: a worker crashed inside a child that had not finished
    crashedAfter,  \* history: a worker crashed after the child finished and before the root had its result
    refused        \* history: a worker lost the root's lease while it still held the child's

vars == <<clock, lease, root, child, appr, write, holds, pc, checked, crashes, sent, entries, late, unapproved,
          crashedBefore, crashedAfter, refused>>
store == <<lease, root, child, appr, write>>
history == <<unapproved, crashedBefore, crashedAfter, refused>>

TypeOK ==
    /\ clock \in 0..MaxClock
    /\ lease \in [Runs -> [epoch : 0..MaxGen, holder : Workers \cup {NoWorker}, until : 0..(MaxClock + TTL)]]
    /\ root \in [st : RootStates, link : Ids \cup {NoId}, created : BOOLEAN, alias : 0..Calls,
                 result : Texts \cup {NoText}, counted : 0..MaxAttempts]
    /\ child \in [Ids -> [st : ChildStates, k : 1..(Calls + 1), attempts : 0..MaxAttempts, receipt : Texts \cup {NoText}]]
    /\ appr \in [Ids -> [1..Calls -> {"none", "pending", "approved"}]]
    /\ write \in [Ids -> [1..Calls -> {"absent", "started", "completed"}]]
    /\ holds \in [Workers -> SUBSET Runs]
    /\ pc \in [Workers -> Stages]
    /\ checked \in [Workers -> BOOLEAN]
    /\ crashes \in 0..MaxCrashes
    /\ sent \in [Ids -> 0..MaxAttempts]
    /\ entries \in [Ids -> [1..Calls -> 0..2]]
    /\ late \in [Workers -> 0..2]
    /\ {unapproved, crashedBefore, crashedAfter, refused} \subseteq BOOLEAN

Init ==
    /\ clock = 0
    /\ lease = [r \in Runs |-> [epoch |-> 0, holder |-> NoWorker, until |-> 0]]
    /\ root = [st |-> "calls", link |-> NoId, created |-> FALSE, alias |-> 0, result |-> NoText, counted |-> 0]
    /\ child = [c \in Ids |-> [st |-> "absent", k |-> 1, attempts |-> 0, receipt |-> NoText]]
    /\ appr = [c \in Ids |-> [n \in 1..Calls |-> "none"]]
    /\ write = [c \in Ids |-> [n \in 1..Calls |-> "absent"]]
    /\ holds = [w \in Workers |-> {}]
    /\ pc = [w \in Workers |-> "idle"]
    /\ checked = [w \in Workers |-> FALSE]
    /\ crashes = 0
    /\ sent = [c \in Ids |-> 0]
    /\ entries = [c \in Ids |-> [n \in 1..Calls |-> 0]]
    /\ late = [w \in Workers |-> 0]
    /\ unapproved = FALSE /\ crashedBefore = FALSE /\ crashedAfter = FALSE /\ refused = FALSE

-----------------------------------------------------------------------------
(* The design's checks, one definition each, so that a mutant replaces one. *)

Live(w, r) == r \in holds[w] /\ lease[r].holder = w /\ clock < lease[r].until
Free(r) == lease[r].holder = NoWorker \/ lease[r].until <= clock   \* equality expires
LinkIds == {DerivedId}                                             \* the id a call's link names
Linkable == root.st = "calls"                                      \* a call is linked once, before its child exists
RootChecked(w) == checked[w]                                       \* the root's lease was checked before this child write
Creatable(c) == child[c].st = "absent" /\ ~root.created            \* a child created once is never created again
AttemptsNow(c) == child[c].attempts                                \* the attempts a resumed child counts on from
ApprovedFor(c, k) == appr[c][k] = "approved"                       \* a write starts under its own approval
Startable(c, k) == write[c][k] = "absent"                          \* only a write with no record is started
ResultsOf(c) == IF child[c].st = "finished" THEN {child[c].receipt} ELSE {} \* the call's result is the child's receipt

Here(w) == root.link  \* the child a worker inside the delegation runs: the one the root links to
Guarded(w, c) == RootChecked(w) /\ Live(w, c)
(* A guarded child write was accepted: the next one needs a new check. *)
Accepted(w) ==
    /\ checked' = [checked EXCEPT ![w] = FALSE]
    /\ late' = [late EXCEPT ![w] = IF Live(w, Root) THEN 0 ELSE IF @ < 2 THEN @ + 1 ELSE @]
Freed(w, rs) == [r \in Runs |-> IF r \in rs /\ lease[r].holder = w THEN [lease[r] EXCEPT !.holder = NoWorker, !.until = 0] ELSE lease[r]]
Taken(w, r) == [lease EXCEPT ![r] = [epoch |-> @.epoch + 1, holder |-> w, until |-> clock + TTL]]

-----------------------------------------------------------------------------
(* Leases and the clock. *)

AcquireRoot(w) ==
    /\ pc[w] = "idle"
    /\ holds[w] = {}
    /\ root.st # "finished"
    /\ Free(Root)
    /\ lease[Root].epoch < MaxGen
    /\ lease' = Taken(w, Root)
    /\ holds' = [holds EXCEPT ![w] = {Root}]
    /\ pc' = [pc EXCEPT ![w] = "root"]
    /\ checked' = [checked EXCEPT ![w] = FALSE]
    /\ late' = [late EXCEPT ![w] = 0]
    /\ UNCHANGED <<clock, root, child, appr, write, crashes, sent, entries, history>>

(* The worker enters the linked child under the child's own lease, after the root's lease was checked. *)
AcquireChild(w) ==
    /\ pc[w] = "root"
    /\ root.st = "linked"
    /\ Live(w, Root)
    /\ child[Here(w)].st # "finished"
    /\ Free(Here(w))
    /\ lease[Here(w)].epoch < MaxGen
    /\ lease' = Taken(w, Here(w))
    /\ holds' = [holds EXCEPT ![w] = @ \cup {Here(w)}]
    /\ pc' = [pc EXCEPT ![w] = "child"]
    /\ UNCHANGED <<clock, root, child, appr, write, checked, crashes, sent, entries, late, history>>

Renew(w, r) ==
    /\ Live(w, r)
    /\ lease[r].until < clock + TTL
    /\ lease' = [lease EXCEPT ![r].until = clock + TTL]
    /\ UNCHANGED <<clock, root, child, appr, write, holds, pc, checked, crashes, sent, entries, late, history>>

(* The worker stops for a failure it can resume from, or because it found a lease it held has ended. *)
Stop(w) ==
    /\ pc[w] # "idle"
    /\ lease' = Freed(w, holds[w])
    /\ holds' = [holds EXCEPT ![w] = {}]
    /\ pc' = [pc EXCEPT ![w] = "idle"]
    /\ refused' = (refused \/ (pc[w] \in InChild /\ ~Live(w, Root) /\ Live(w, Here(w))))
    /\ UNCHANGED <<clock, root, child, appr, write, checked, crashes, sent, entries, late, unapproved, crashedBefore, crashedAfter>>

Crash(w) ==
    /\ pc[w] # "idle"
    /\ crashes < MaxCrashes
    /\ crashes' = crashes + 1
    /\ holds' = [holds EXCEPT ![w] = {}]
    /\ pc' = [pc EXCEPT ![w] = "idle"]
    /\ crashedBefore' = (crashedBefore \/ (pc[w] \in InChild /\ child[Here(w)].st # "finished"))
    /\ crashedAfter' = (crashedAfter \/ (root.st = "linked" /\ child[Here(w)].st = "finished"))
    /\ UNCHANGED <<clock, store, checked, sent, entries, late, unapproved, refused>>

Tick ==
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ UNCHANGED <<store, holds, pc, checked, crashes, sent, entries, late, history>>

-----------------------------------------------------------------------------
(* The root's writes. Each lands only under the root's live lease. *)

Link(w) ==
    /\ pc[w] = "root"
    /\ Live(w, Root)
    /\ Linkable
    /\ \E c \in LinkIds : root' = [root EXCEPT !.st = "linked", !.link = c, !.created = FALSE]
    /\ UNCHANGED <<clock, lease, child, appr, write, holds, pc, checked, crashes, sent, entries, late, history>>

RecordCreated(w) ==
    /\ pc[w] = "child"
    /\ Live(w, Root)
    /\ child[Here(w)].st # "absent"
    /\ ~root.created
    /\ root' = [root EXCEPT !.created = TRUE]
    /\ UNCHANGED <<clock, lease, child, appr, write, holds, pc, checked, crashes, sent, entries, late, history>>

(* The child waits for a person: the root shows its approval under an alias, waits too, and both leases are released. *)
Pause(w) ==
    /\ pc[w] = "child"
    /\ Live(w, Root)
    /\ LET c == Here(w) IN
        /\ child[c].st = "tools"
        /\ appr[c][child[c].k] = "pending"
        /\ root' = [root EXCEPT !.alias = child[c].k]
    /\ lease' = Freed(w, holds[w])
    /\ holds' = [holds EXCEPT ![w] = {}]
    /\ pc' = [pc EXCEPT ![w] = "idle"]
    /\ UNCHANGED <<clock, child, appr, write, checked, crashes, sent, entries, late, history>>

(* The call's result is saved in the root, with the attempts the child counted. *)
SettleRoot(w) ==
    /\ pc[w] \in {"root", "child"}
    /\ Live(w, Root)
    /\ root.st = "linked"
    /\ \E t \in ResultsOf(Here(w)) :
          root' = [root EXCEPT !.st = "settled", !.result = t, !.counted = child[Here(w)].attempts]
    /\ lease' = Freed(w, holds[w] \ {Root})
    /\ holds' = [holds EXCEPT ![w] = {Root}]
    /\ pc' = [pc EXCEPT ![w] = "root"]
    /\ UNCHANGED <<clock, child, appr, write, checked, crashes, sent, entries, late, history>>

FinishRoot(w) ==
    /\ pc[w] = "root"
    /\ Live(w, Root)
    /\ root.st = "settled"
    /\ root' = [root EXCEPT !.st = "finished"]
    /\ lease' = Freed(w, holds[w])
    /\ holds' = [holds EXCEPT ![w] = {}]
    /\ pc' = [pc EXCEPT ![w] = "idle"]
    /\ UNCHANGED <<clock, child, appr, write, checked, crashes, sent, entries, late, history>>

-----------------------------------------------------------------------------
(* The child's writes. Each lands only under the child's live lease; a guarded one needs the root checked first. *)

CheckRoot(w) ==
    /\ pc[w] \in {"child", "asked"}
    /\ ~checked[w]
    /\ Live(w, Root)
    /\ checked' = [checked EXCEPT ![w] = TRUE]
    /\ UNCHANGED <<clock, store, holds, pc, crashes, sent, entries, late, history>>

Create(w) ==
    /\ pc[w] = "child"
    /\ Creatable(Here(w))
    /\ Guarded(w, Here(w))
    /\ child' = [child EXCEPT ![Here(w)].st = "model"]
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, root, appr, write, holds, pc, crashes, sent, entries, history>>

(* The attempt is counted in the child before the request is sent. *)
Attempt(w) ==
    /\ pc[w] = "child"
    /\ root.created
    /\ child[Here(w)].st = "model"
    /\ Guarded(w, Here(w))
    /\ sent[Here(w)] < MaxAttempts
    /\ child' = [child EXCEPT ![Here(w)].attempts = AttemptsNow(Here(w)) + 1]
    /\ sent' = [sent EXCEPT ![Here(w)] = @ + 1]
    /\ pc' = [pc EXCEPT ![w] = "asked"]
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, root, appr, write, holds, crashes, entries, history>>

(* The model asks for the next write, or answers: the child then finishes and keeps its receipt in the same write. *)
Answer(w) ==
    /\ pc[w] = "asked"
    /\ Guarded(w, Here(w))
    /\ IF child[Here(w)].k <= Calls
          THEN child' = [child EXCEPT ![Here(w)].st = "tools"]
          ELSE \E t \in Texts : child' = [child EXCEPT ![Here(w)].st = "finished", ![Here(w)].receipt = t]
    /\ pc' = [pc EXCEPT ![w] = "child"]
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, root, appr, write, holds, crashes, sent, entries, history>>

AskPerson(w) ==
    /\ pc[w] = "child"
    /\ LET c == Here(w) IN
        /\ child[c].st = "tools"
        /\ Live(w, c)
        /\ appr[c][child[c].k] = "none"
        /\ ~ApprovedFor(c, child[c].k)
        /\ appr' = [appr EXCEPT ![c][child[c].k] = "pending"]
    /\ UNCHANGED <<clock, lease, root, child, write, holds, pc, checked, crashes, sent, entries, late, history>>

(* A person approves what the root's alias names; no lease is needed. *)
Decide ==
    /\ root.alias # 0
    /\ appr[root.link][root.alias] = "pending"
    /\ appr' = [appr EXCEPT ![root.link][root.alias] = "approved"]
    /\ UNCHANGED <<clock, lease, root, child, write, holds, pc, checked, crashes, sent, entries, late, history>>

StartWrite(w) ==
    /\ pc[w] = "child"
    /\ LET c == Here(w)
           k == child[c].k IN
        /\ child[c].st = "tools"
        /\ Startable(c, k)
        /\ ApprovedFor(c, k)
        /\ Guarded(w, c)
        /\ write' = [write EXCEPT ![c][k] = "started"]
        /\ unapproved' = (unapproved \/ appr[c][k] # "approved")
    /\ pc' = [pc EXCEPT ![w] = "started"]
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, root, child, appr, holds, crashes, sent, entries, crashedBefore, crashedAfter, refused>>

EnterWrite(w) ==
    /\ pc[w] = "started"
    /\ LET c == Here(w)
           k == child[c].k IN
        /\ Live(w, c)
        /\ entries[c][k] < 2
        /\ entries' = [entries EXCEPT ![c][k] = @ + 1]
    /\ pc' = [pc EXCEPT ![w] = "entered"]
    /\ UNCHANGED <<clock, store, holds, checked, crashes, sent, late, history>>

CompleteWrite(w) ==
    /\ pc[w] = "entered"
    /\ LET c == Here(w) IN
        /\ Live(w, c)
        /\ write' = [write EXCEPT ![c][child[c].k] = "completed"]
    /\ pc' = [pc EXCEPT ![w] = "child"]
    /\ UNCHANGED <<clock, lease, root, child, appr, holds, checked, crashes, sent, entries, late, history>>

(* The write's recorded outcome is read back, by whichever worker runs the child, and the child goes on. *)
Advance(w) ==
    /\ pc[w] = "child"
    /\ LET c == Here(w) IN
        /\ child[c].st = "tools"
        /\ write[c][child[c].k] = "completed"
        /\ Guarded(w, c)
        /\ child' = [child EXCEPT ![c].k = @ + 1, ![c].st = "model"]
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, root, appr, write, holds, pc, crashes, sent, entries, history>>

Next ==
    \/ \E w \in Workers :
          \/ AcquireRoot(w) \/ AcquireChild(w) \/ Stop(w) \/ Crash(w)
          \/ Link(w) \/ RecordCreated(w) \/ Pause(w) \/ SettleRoot(w) \/ FinishRoot(w)
          \/ CheckRoot(w) \/ Create(w) \/ Attempt(w) \/ Answer(w) \/ AskPerson(w)
          \/ StartWrite(w) \/ EnterWrite(w) \/ CompleteWrite(w) \/ Advance(w)
          \/ \E r \in Runs : Renew(w, r)
    \/ Decide
    \/ Tick

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties. They use none of the check definitions above, so a mutant   *)
(* that changes a check is judged against the unchanged property.          *)

(* C1: a delegation never has more than one child run, whatever crashes and takeovers happen. *)
C1_OneChild == Cardinality({c \in Ids : child[c].st # "absent"}) <= 1

(* C2: a worker whose lease of the root ended makes at most the one guarded child write it had already checked. *)
C2_AncestorFence == \A w \in Workers : late[w] <= 1

(* C3: a child's write is entered at most once, whatever crashes and takeovers happen. *)
C3_AtMostOneEntry == \A c \in Ids, k \in 1..Calls : entries[c][k] <= 1

(* C4: the link to the child never names another run once it is saved. *)
C4_LinkImmutable == [][root.link # NoId => root'.link = root.link]_vars

(* C5: the root's result of the call is the receipt of its finished child. *)
C5_ResultHasReceipt ==
    root.result # NoText => /\ child[root.link].st = "finished"
                            /\ child[root.link].receipt = root.result

(* C6: no attempt a child sent is ever given back: the child counts every one, and the root what the child counted. *)
C6_AttemptsKept ==
    /\ \A c \in Ids : child[c].attempts >= sent[c]
    /\ root.st \in {"settled", "finished"} => root.counted >= sent[root.link]

(* C7: a child's write starts only under the approval that was requested for it and decided through the root. *)
C7_OwnApproval == ~unapproved

-----------------------------------------------------------------------------
(* Reachability witnesses. TLC must report each of these as violated: a    *)
(* violation is a behaviour that reaches the state, so the properties above *)
(* are not passing because nothing happens.                                *)

(* The whole delegation: every write approved and entered, the receipt read, the root finished. *)
NoFinish == root.st # "finished"

(* A worker crashed inside the unfinished child, and the delegation still finished. *)
NoCrashBeforeReceipt == ~(crashedBefore /\ root.st = "finished")

(* A worker crashed after the receipt was written and before the root had the result, and the root still finished. *)
NoCrashAfterReceipt == ~(crashedAfter /\ root.st = "finished")

(* A worker lost the root's lease while it still held the child's. *)
NoStaleParent == ~refused

(* A guarded child write that was already checked landed after the root's lease ended. *)
NoLateWrite == \A w \in Workers : late[w] = 0

(* A write a crash left started: nobody enters it again. *)
NoUnknownWrite == ~(crashedBefore /\ \E c \in Ids, k \in 1..Calls : write[c][k] = "started" /\ \A w \in Workers : pc[w] = "idle")
=============================================================================
