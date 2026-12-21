--------------------- MODULE M13_NonOwnerCallsHandler ---------------------
\* mutant: a process that is not the owner calls the handler
\* A process that finds the operation Executing under a live lease takes the
\* call over and goes on to the handler, and the owner check at the handler
\* call is dropped.
\* override: Classify <- M13_Classify
\* override: OwnerOk <- M13_OwnerOk
\* target: P1_HandlerOnlyWhenAuthorized
EXTENDS ToolOperation

M13_OwnerOk(p, r) == TRUE

M13_Classify(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "classify"
    /\ CasOk(p)
    /\ IF LeaseEnded(op[o])
       THEN /\ op' = Settle(o, CancelledOutcome(op[o].call))
            /\ AfterWrite(p, "idle")
       ELSE /\ UNCHANGED op
            /\ AfterRead(p, "dispatch")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>
=============================================================================
