---------------------------- MODULE OwnerLease ----------------------------
\* proposal: NOT the design. The smallest change found for finding F1: an owner lease on Executing
\* The Executing write also records a lease that ends LeaseTicks later on the
\* store clock. The process that wrote Executing calls the handler only while
\* its lease is live and gives up otherwise; another process records Unknown
\* only after the lease ended. In the runtime the lease would have to outlast
\* the tool timeout, so that the handler is cancelled before the lease ends;
\* here the handler call is one step, checked against the clock.
\* override: StartExecuting <- OL_StartExecuting
\* override: Dispatch <- OL_Dispatch
\* override: Classify <- OL_Classify
\* checks: F1_NoEffectAfterUnknown P1_EffectOnlyWhenAuthorized P2_ApprovalOnceForItsBinding P3_ConfirmedWriteNeverRunsAgain P4_UnknownNeverRetried P5_OneMoveToExecuting P6_SubstitutedNeverRan P7_ResultReadOnlyUnderItsBinding TransitionsFollowTable
EXTENDS ToolOperation

LeaseTicks == 1

OL_StartExecuting(p) ==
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
             /\ op' = [op EXCEPT ![o].st = "Expired"]
             /\ appr' = [appr EXCEPT ![o].st = "Expired"]
             /\ UNCHANGED <<execMoves, apprUses>>
             /\ AfterWrite(p, "idle")
          ELSE
             /\ UNCHANGED <<op, appr, execMoves, apprUses>>
             /\ AfterRead(p, "idle")
       ELSE
          /\ op' = [op EXCEPT ![o] = [st |-> "Executing", call |-> op[o].call, args |-> op[o].args,
                                      ran |-> h, lease |-> clock + LeaseTicks]]
          /\ appr' = IF NeedsApproval(c) THEN [appr EXCEPT ![o].st = "Used"] ELSE appr
          /\ execMoves' = [execMoves EXCEPT ![o] = @ + 1]
          /\ apprUses' = IF NeedsApproval(c) THEN [apprUses EXCEPT ![o] = @ + 1] ELSE apprUses
          /\ AfterWrite(p, "dispatch")

OL_Dispatch(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "dispatch"
    /\ IF clock < op[o].lease
       THEN /\ effects' = [effects EXCEPT ![o] = @ + 1]
            /\ AfterRead(p, "record")
       ELSE /\ UNCHANGED effects
            /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, op, appr, crashes, proposals, execMoves, apprUses>>

OL_Classify(p) ==
    LET o == OpOf(cur[p].call) IN
    /\ pc[p] = "classify"
    /\ CasOk(p)
    /\ IF clock >= op[o].lease
       THEN /\ op' = [op EXCEPT ![o].st = IF IsWrite(op[o].call) THEN "Unknown" ELSE "Cancelled"]
            /\ AfterWrite(p, "idle")
       ELSE /\ UNCHANGED op
            /\ AfterRead(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, crashes, proposals, execMoves, apprUses>>
=============================================================================
