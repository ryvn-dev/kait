------------------ MODULE M01a_SkipGateOnRecordedVerdict ------------------
\* mutant: skip the gate when a cached result exists (the recorded Authorized verdict is reused)
\* A process that finds the gate's verdict already recorded reuses it instead
\* of asking the gate again for its own arguments.
\* override: Stage <- M01a_Stage
\* target: P1_HandlerOnlyWhenAuthorized
EXTENDS ToolOperation

M01a_Stage(c, h) ==
    LET r == op[OpOf(c)] IN
    IF r.st = "None" THEN "create"
    ELSE IF r.st = "Authorized" THEN "mw"
    ELSE IF r.st \in GateStates THEN "gate"
    ELSE IF r.st = "Executing" THEN "classify"
    ELSE IF r.st = "Confirmed" /\ ReadBindingOk(r, h) THEN "read"
    ELSE "idle"
=============================================================================
