----------------------------- MODULE DurableStep -----------------------------
(***************************************************************************)
(* Durable steps of one run under a run lease, as the 0.2 design          *)
(* describes it: one worker at a time holds the run, and another worker   *)
(* continues a stopped run without executing a started step twice.        *)
(*                                                                         *)
(* Actors: workers (processes that acquire the run's lease and run its     *)
(* steps), an operator who reconciles a started step under a fresh lease, *)
(* a versioned store with one lease row per run, and the store's clock.   *)
(*                                                                         *)
(* Order of one step, as designed: the worker holds a live lease; it       *)
(* records the step Started with its lease's epoch in one versioned store *)
(* write that checks the lease; it checks the lease again and only then   *)
(* enters the step's block; it records the block's outcome in one         *)
(* versioned write that checks the lease and the step's start epoch. A    *)
(* worker that reaches a recorded step compares the binding first and     *)
(* replays a terminal outcome; a Started step is never entered again.     *)
(*                                                                         *)
(* Idealisations, each one a limit of what a result means:                *)
(* - A lease grant is its epoch and holder; the random nonce of the       *)
(*   implementation is folded into the epoch, which only grows.           *)
(* - Time is a counter 0..MaxClock that only moves forward. There is one  *)
(*   clock, the store's: the worker's local watchdog, which ends its work *)
(*   before the store's expiry, is not modelled; a worker acts only       *)
(*   through actions the store guards. Clocks that disagree are not       *)
(*   modelled.                                                             *)
(* - The run version is abstracted to one flag per worker, "fresh": TRUE  *)
(*   while nothing was written since the worker last read the run. A      *)
(*   compare-and-set succeeds exactly when the version a worker read is   *)
(*   still current, so the flag gives the same outcomes as a number. The  *)
(*   version counter is kept only to bound the number of writes.          *)
(* - Acquire, renew, release and every store write are atomic: one row    *)
(*   lock and one transaction each.                                        *)
(* - The run exists from the start; reserving a run id before its first   *)
(*   write, deleting a run and the approval lease of callAfterApproval    *)
(*   are not modelled.                                                     *)
(* - A crash loses the worker's memory and its grant, never the store;    *)
(*   the worker may acquire again at once, as a new process would.         *)
(* - External effects are not modelled as state: an entered block may     *)
(*   cause its effect at any later time, also after its worker crashed or *)
(*   lost the lease. The properties count entries into a block, which the *)
(*   runtime controls, never effects, which it cannot.                     *)
(* - An operator reconciles only with a definitive external outcome; how  *)
(*   it learns that outcome is outside the model.                          *)
(* - Bounds disable transitions beyond them; stuttering is allowed. No    *)
(*   progress (liveness) is claimed.                                       *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Workers,     \* processes that may acquire the run's lease
    Steps,       \* durable step keys of the run
    Bindings,    \* the boundTo values a step may be called with
    TTL,         \* clock ticks a lease lives after an acquire or a renewal
    MaxClock,    \* last value of the clock
    MaxGen,      \* last lease epoch (generation)
    MaxCrashes,  \* crashes allowed in one behaviour
    MaxVersion,  \* last run version: bounds the number of writes
    NoWorker, NoStep, NoBinding

ASSUME
    /\ TTL \in Nat \ {0}
    /\ MaxClock \in Nat /\ MaxGen \in Nat /\ MaxCrashes \in Nat /\ MaxVersion \in Nat
    /\ NoWorker \notin Workers /\ NoStep \notin Steps /\ NoBinding \notin Bindings

StepStates == {"Absent", "Started", "Completed", "Failed"}
Terminal == {"Completed", "Failed"}
Stages == {"idle", "started", "entered"}

NoGrant == [held |-> FALSE, epoch |-> 0, until |-> 0]
Idle == [at |-> "idle", s |-> NoStep, b |-> NoBinding]
NoRecord == [st |-> "Absent", epoch |-> 0, bind |-> NoBinding, res |-> NoBinding]

VARIABLES
    clock,         \* the store's clock
    lease,         \* store: the run's lease row: current epoch, holder (NoWorker when free) and end
    finished,      \* store: the run is finished
    version,       \* store: the run version, bounding the number of writes
    step,          \* store: step[s] is the record of step s: state, start epoch, binding and recorded result
    grant,         \* worker memory: the grant a worker holds: epoch and end as it last learned them
    fresh,         \* worker memory: TRUE while nothing was written since the worker read the run
    pc,            \* worker memory: idle, or the step and binding it started or entered
    crashes,       \* crashes so far
    entries,       \* world: how many times each step's block was entered
    startedUnder,  \* history: the epoch of the grant that started each step, whatever the record says
    dead,          \* history: epochs that ended: expired, released or replaced
    staleAccepted, \* history: a write was accepted without the live grant of the store's lease row
    staleCas,      \* history: a write was accepted from a stale read of the run
    badReplay,     \* history: a recorded outcome was handed to a call with another binding
    premature,     \* history: a step was reconciled while the grant that started it was live
    reconciled,    \* history: an operator reconciled a started step
    replayed,      \* history: a recorded outcome was replayed to a call with its binding
    crashedInStep, \* history: a worker crashed after entering a block
    staleRejected  \* history: the store refused a worker whose grant had ended

vars == <<clock, lease, finished, version, step, grant, fresh, pc, crashes, entries, startedUnder, dead,
          staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

TypeOK ==
    /\ clock \in 0..MaxClock
    /\ lease \in [epoch : 0..MaxGen, holder : Workers \cup {NoWorker}, until : 0..(MaxClock + TTL)]
    /\ finished \in BOOLEAN
    /\ version \in 0..MaxVersion
    /\ step \in [Steps -> [st : StepStates, epoch : 0..MaxGen, bind : Bindings \cup {NoBinding}, res : Bindings \cup {NoBinding}]]
    /\ grant \in [Workers -> [held : BOOLEAN, epoch : 0..MaxGen, until : 0..(MaxClock + TTL)]]
    /\ fresh \in [Workers -> BOOLEAN]
    /\ pc \in [Workers -> [at : Stages, s : Steps \cup {NoStep}, b : Bindings \cup {NoBinding}]]
    /\ crashes \in 0..MaxCrashes
    /\ entries \in [Steps -> 0..2]
    /\ startedUnder \in [Steps -> 0..MaxGen]
    /\ dead \subseteq 1..MaxGen
    /\ {staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected} \subseteq BOOLEAN

Init ==
    /\ clock = 0
    /\ lease = [epoch |-> 0, holder |-> NoWorker, until |-> 0]
    /\ finished = FALSE
    /\ version = 1
    /\ step = [s \in Steps |-> NoRecord]
    /\ grant = [w \in Workers |-> NoGrant]
    /\ fresh = [w \in Workers |-> TRUE]
    /\ pc = [w \in Workers |-> Idle]
    /\ crashes = 0
    /\ entries = [s \in Steps |-> 0]
    /\ startedUnder = [s \in Steps |-> 0]
    /\ dead = {}
    /\ staleAccepted = FALSE /\ staleCas = FALSE /\ badReplay = FALSE /\ premature = FALSE
    /\ reconciled = FALSE /\ replayed = FALSE /\ crashedInStep = FALSE /\ staleRejected = FALSE

-----------------------------------------------------------------------------
(* The design's checks, one definition each, so that a mutant replaces one. *)

Free == lease.holder = NoWorker \/ lease.until <= clock           \* equality expires
AcquireOk == Free                                                  \* a live lease refuses a second worker
LiveMatch(w) ==                                                    \* the store's lease row is this worker's grant and is live
    /\ grant[w].held
    /\ lease.holder = w
    /\ lease.epoch = grant[w].epoch
    /\ clock < lease.until
RenewLive(w) == clock < lease.until                                \* a renewal never extends an ended lease
CasOk(w) == fresh[w]                                               \* the version the worker read is current
SettleGrantOk(w) == LiveMatch(w)                                   \* the block's outcome is recorded under the live grant
Startable(s, w) == step[s].st = "Absent"                           \* only a step with no record is started
RecordedEpoch(w) == grant[w].epoch                                 \* the start records the grant's epoch
SettleRecordOk(s, w) == step[s].st = "Started" /\ step[s].epoch = grant[w].epoch \* the block's own start, by its grant
ReplayOk(s, b) == step[s].bind = b                                 \* a recorded outcome only for its binding
ReconcileGrantOk(s, w) == LiveMatch(w) /\ step[s].epoch < grant[w].epoch \* a fresh grant, later than the start
Reconcilable(s) == step[s].st = "Started"                          \* only an unsettled step is reconciled

StarterLive(s) == lease.epoch = startedUnder[s] /\ lease.holder # NoWorker /\ clock < lease.until

Wrote(w) == fresh' = [x \in Workers |-> x = w]
Accepted(w) ==
    /\ staleAccepted' = (staleAccepted \/ ~LiveMatch(w))
    /\ staleCas' = (staleCas \/ ~fresh[w])

-----------------------------------------------------------------------------
(* Lease actions: acquire, renew, release, and the clock. None moves the run version. *)

Acquire(w) ==
    /\ ~grant[w].held
    /\ pc[w] = Idle
    /\ ~finished
    /\ AcquireOk
    /\ lease.epoch < MaxGen
    /\ lease' = [epoch |-> lease.epoch + 1, holder |-> w, until |-> clock + TTL]
    /\ grant' = [grant EXCEPT ![w] = [held |-> TRUE, epoch |-> lease.epoch + 1, until |-> clock + TTL]]
    /\ dead' = IF lease.epoch = 0 THEN dead ELSE dead \cup {lease.epoch}
    /\ UNCHANGED <<clock, finished, version, step, fresh, pc, crashes, entries, startedUnder,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

Renew(w) ==
    /\ grant[w].held
    /\ lease.holder = w
    /\ lease.epoch = grant[w].epoch
    /\ RenewLive(w)
    /\ lease.until < clock + TTL
    /\ lease' = [lease EXCEPT !.until = clock + TTL]
    /\ grant' = [grant EXCEPT ![w].until = clock + TTL]
    /\ UNCHANGED <<clock, finished, version, step, fresh, pc, crashes, entries, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* The block of withRunLease ended; the release clears the row only if it is still this grant. *)
Release(w) ==
    /\ grant[w].held
    /\ IF lease.holder = w /\ lease.epoch = grant[w].epoch
          THEN /\ lease' = [lease EXCEPT !.holder = NoWorker, !.until = 0]
               /\ dead' = dead \cup {lease.epoch}
          ELSE UNCHANGED <<lease, dead>>
    /\ grant' = [grant EXCEPT ![w] = NoGrant]
    /\ pc' = [pc EXCEPT ![w] = Idle]
    /\ UNCHANGED <<clock, finished, version, step, fresh, crashes, entries, startedUnder,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

Tick ==
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ dead' = IF lease.holder # NoWorker /\ lease.until <= clock + 1 THEN dead \cup {lease.epoch} ELSE dead
    /\ UNCHANGED <<lease, finished, version, step, grant, fresh, pc, crashes, entries, startedUnder,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

-----------------------------------------------------------------------------
(* Worker actions. *)

Load(w) ==
    /\ ~fresh[w]
    /\ fresh' = [fresh EXCEPT ![w] = TRUE]
    /\ UNCHANGED <<clock, lease, finished, version, step, grant, pc, crashes, entries, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* Records the step Started with the grant's epoch, before the block runs. *)
Start(w, s, b) ==
    /\ pc[w] = Idle
    /\ LiveMatch(w)
    /\ CasOk(w)
    /\ ~finished
    /\ Startable(s, w)
    /\ version < MaxVersion
    /\ step' = [step EXCEPT ![s] = [st |-> "Started", epoch |-> RecordedEpoch(w), bind |-> b, res |-> NoBinding]]
    /\ startedUnder' = [startedUnder EXCEPT ![s] = grant[w].epoch]
    /\ version' = version + 1
    /\ Wrote(w)
    /\ Accepted(w)
    /\ pc' = [pc EXCEPT ![w] = [at |-> "started", s |-> s, b |-> b]]
    /\ UNCHANGED <<clock, lease, finished, grant, crashes, entries, dead,
                   badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* After the start committed, the runtime checks the lease again and only then enters the block. *)
Enter(w) ==
    /\ pc[w].at = "started"
    /\ LiveMatch(w)
    /\ entries[pc[w].s] < 2
    /\ entries' = [entries EXCEPT ![pc[w].s] = @ + 1]
    /\ pc' = [pc EXCEPT ![w].at = "entered"]
    /\ UNCHANGED <<clock, lease, finished, version, step, grant, fresh, crashes, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* The block returned or threw a known failure: its outcome is recorded under the grant that started it. *)
Settle(w, out) ==
    /\ pc[w].at = "entered"
    /\ SettleGrantOk(w)
    /\ CasOk(w)
    /\ ~finished
    /\ SettleRecordOk(pc[w].s, w)
    /\ version < MaxVersion
    /\ step' = [step EXCEPT ![pc[w].s] = [@ EXCEPT !.st = out, !.res = pc[w].b]]
    /\ version' = version + 1
    /\ Wrote(w)
    /\ Accepted(w)
    /\ pc' = [pc EXCEPT ![w] = Idle]
    /\ UNCHANGED <<clock, lease, finished, grant, crashes, entries, startedUnder, dead,
                   badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* The block was cancelled, its outcome is unknown, or its result cannot be recorded: the step stays Started and the worker goes on. *)
Abandon(w) ==
    /\ pc[w].at \in {"started", "entered"}
    /\ pc' = [pc EXCEPT ![w] = Idle]
    /\ UNCHANGED <<clock, lease, finished, version, step, grant, fresh, crashes, entries, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* A worker reaches a recorded step: binding first, then the recorded outcome, under its live grant. *)
Replay(w, s, b) ==
    /\ pc[w] = Idle
    /\ LiveMatch(w)
    /\ step[s].st \in Terminal
    /\ ReplayOk(s, b)
    /\ badReplay' = (badReplay \/ step[s].bind # b)
    /\ replayed' = TRUE
    /\ UNCHANGED <<clock, lease, finished, version, step, grant, fresh, pc, crashes, entries, startedUnder, dead,
                   staleAccepted, staleCas, premature, reconciled, crashedInStep, staleRejected>>

(* An operator holding a fresh grant records the confirmed outcome of a step an earlier grant started. *)
Reconcile(w, s, out) ==
    /\ pc[w] = Idle
    /\ ReconcileGrantOk(s, w)
    /\ CasOk(w)
    /\ ~finished
    /\ Reconcilable(s)
    /\ version < MaxVersion
    /\ step' = [step EXCEPT ![s] = [@ EXCEPT !.st = out, !.res = step[s].bind]]
    /\ premature' = (premature \/ StarterLive(s))
    /\ reconciled' = TRUE
    /\ version' = version + 1
    /\ Wrote(w)
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, finished, grant, pc, crashes, entries, startedUnder, dead,
                   badReplay, replayed, crashedInStep, staleRejected>>

Finish(w) ==
    /\ pc[w] = Idle
    /\ LiveMatch(w)
    /\ CasOk(w)
    /\ ~finished
    /\ version < MaxVersion
    /\ finished' = TRUE
    /\ version' = version + 1
    /\ Wrote(w)
    /\ Accepted(w)
    /\ UNCHANGED <<clock, lease, step, grant, pc, crashes, entries, startedUnder, dead,
                   badReplay, premature, reconciled, replayed, crashedInStep, staleRejected>>

(* A worker whose grant ended tries to renew, check or write: the store refuses it and its block is cancelled. *)
RejectLate(w) ==
    /\ grant[w].held
    /\ ~LiveMatch(w)
    /\ staleRejected' = TRUE
    /\ grant' = [grant EXCEPT ![w] = NoGrant]
    /\ pc' = [pc EXCEPT ![w] = Idle]
    /\ UNCHANGED <<clock, lease, finished, version, step, fresh, crashes, entries, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, crashedInStep>>

(* The worker's process stops; it restarts at once with no memory and no grant. *)
Crash(w) ==
    /\ crashes < MaxCrashes
    /\ grant[w].held \/ pc[w] # Idle
    /\ crashes' = crashes + 1
    /\ crashedInStep' = (crashedInStep \/ pc[w].at = "entered")
    /\ grant' = [grant EXCEPT ![w] = NoGrant]
    /\ pc' = [pc EXCEPT ![w] = Idle]
    /\ fresh' = [fresh EXCEPT ![w] = FALSE]
    /\ UNCHANGED <<clock, lease, finished, version, step, entries, startedUnder, dead,
                   staleAccepted, staleCas, badReplay, premature, reconciled, replayed, staleRejected>>

Next ==
    \/ \E w \in Workers :
          \/ Acquire(w) \/ Renew(w) \/ Release(w) \/ Load(w) \/ Enter(w) \/ Abandon(w)
          \/ Finish(w) \/ RejectLate(w) \/ Crash(w)
          \/ \E out \in Terminal : Settle(w, out)
          \/ \E s \in Steps, b \in Bindings : Start(w, s, b) \/ Replay(w, s, b)
          \/ \E s \in Steps, out \in Terminal : Reconcile(w, s, out)
    \/ Tick

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Properties. They use none of the check definitions above, so a mutant   *)
(* that changes a check is judged against the unchanged property.          *)

GrantLive(w) == grant[w].held /\ clock < grant[w].until

(* D1: at most one worker holds a live grant, and an epoch that ended, by expiry, release or replacement, is never live again. *)
D1_SingleCurrentGrant ==
    /\ \A w1, w2 \in Workers : (GrantLive(w1) /\ GrantLive(w2)) => w1 = w2
    /\ \A w \in Workers : GrantLive(w) => grant[w].epoch \notin dead

(* D2: every accepted write was made under the grant the store's lease row holds, while it was live. *)
D2_WritesOnlyUnderLiveGrant == ~staleAccepted

(* D3: a step's block is entered at most once, whatever crashes and takeovers happen. *)
D3_AtMostOneEntry == \A s \in Steps : entries[s] <= 1

(* D4: a Completed or Failed step never changes again. *)
D4_TerminalImmutable ==
    [][\A s \in Steps : step[s].st \in Terminal => step'[s] = step[s]]_vars

(* D5: a recorded outcome is handed only to a call with the binding it was recorded for. *)
D5_ReplayMatchesBinding == ~badReplay

(* D6: a started step is reconciled only after the grant that started it ended. *)
D6_NoPrematureReconcile == ~premature

(* D7: every accepted write compared the run version the writer read, and the version only grows. *)
D7_VersionCas ==
    /\ [](~staleCas)
    /\ [][version' >= version]_vars

-----------------------------------------------------------------------------
(* Reachability witnesses. TLC must report each of these as violated: a    *)
(* violation is a behaviour that reaches the state, so the properties above *)
(* are not passing because nothing happens.                                *)

(* A worker's lease ended before it started the step, and a successor started the absent step under a later epoch. *)
NoTakeoverBeforeStart == ~\E s \in Steps : step[s].st # "Absent" /\ startedUnder[s] >= 2

(* A worker crashed after entering a block; its step stays Started. *)
NoCrashAfterEntry == ~crashedInStep

(* An operator under a fresh grant reconciled a step an earlier grant started. *)
NoReconciliation == ~reconciled

(* The store refused a worker whose grant had ended. *)
NoStaleRejection == ~staleRejected

(* A recorded outcome was replayed to a call with its binding. *)
NoReplay == ~replayed

NeverIn(st) == \A s \in Steps : step[s].st # st
Never_Started == NeverIn("Started")
Never_Completed == NeverIn("Completed")
Never_Failed == NeverIn("Failed")
=============================================================================
