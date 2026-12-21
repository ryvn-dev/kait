----------------- MODULE M08_ConfirmedForSubstitutedAnswer -----------------
\* mutant: a middleware answer is recorded as Confirmed instead of Substituted
\* override: Substitute <- M08_Substitute
\* target: P6_SubstitutedNeverRan
EXTENDS ToolOperation

M08_Substitute(p) ==
    /\ pc[p] = "mw"
    /\ CasOk(p)
    /\ op' = [op EXCEPT ![OpOf(cur[p].call)].st = "Confirmed"]
    /\ AfterWrite(p, "idle")
    /\ UNCHANGED <<clock, appr, effects, calls, orphans, crashes, proposals, execMoves, apprUses, decided, finished>>
=============================================================================
