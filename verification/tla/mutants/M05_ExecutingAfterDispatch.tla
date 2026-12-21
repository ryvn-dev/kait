-------------------- MODULE M05_ExecutingAfterDispatch --------------------
\* mutant: the handler is dispatched first and Executing is written after it
\* override: StartExecuting <- M05_CallFirst
\* override: Dispatch <- M05_WriteExecutingAfter
\* target: P1_HandlerOnlyWhenAuthorized
EXTENDS ToolOperation

M05_CallFirst(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "innermost"
    /\ calls' = [calls EXCEPT ![o] = @ + 1]
    /\ effects' = [effects EXCEPT ![o] = @ + 1]
    /\ AfterRead(p, "dispatch")
    /\ UNCHANGED <<clock, op, appr, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>

M05_WriteExecutingAfter(p) ==
    LET c == cur[p].call
        h == cur[p].hash
        o == OpOf(c)
        a == appr[o]
    IN
    /\ pc[p] = "dispatch"
    /\ CasOk(p)
    /\ UNCHANGED <<clock, effects, calls, orphans, crashes, proposals, decided, finished>>
    /\ IF NeedsApproval(c) /\ ~Permits(a, h) THEN
          IF a.st = "Approved" /\ ~Live(a) THEN
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ UNCHANGED <<execMoves, apprUses>>
             /\ AfterWrite(p, "idle")
          ELSE
             /\ UNCHANGED <<op, appr, execMoves, apprUses>>
             /\ AfterRead(p, "idle")
       ELSE
          /\ op' = [op EXCEPT ![o].st = "Executing", ![o].ran = h,
                              ![o].owner = p, ![o].lease = clock + LeaseTicks]
          /\ appr' = IF NeedsApproval(c) THEN [appr EXCEPT ![o].st = "Used"] ELSE appr
          /\ execMoves' = [execMoves EXCEPT ![o] = @ + 1]
          /\ apprUses' = IF NeedsApproval(c) THEN [apprUses EXCEPT ![o] = @ + 1] ELSE apprUses
          /\ Moves(p, "record", gated[p], TRUE)
          /\ Wrote(p, "record")
=============================================================================
