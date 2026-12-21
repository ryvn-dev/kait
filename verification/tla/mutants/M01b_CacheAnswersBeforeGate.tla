-------------------- MODULE M01b_CacheAnswersBeforeGate --------------------
\* mutant: skip the gate when a cached result exists (a middleware cache answers first)
\* A middleware cache may answer at the gate stage, before the gate decided.
\* override: Substitute <- M01b_Substitute
\* target: P9_NoAnswerBeforeGate
EXTENDS ToolOperation

M01b_Substitute(p) ==
    /\ pc[p] \in {"gate", "mw"}
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Substituted"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>
=============================================================================
