------------------------- MODULE M17_EditSkipsGate -------------------------
\* mutant: the gate is asked about the requested arguments, not the ones the approver changed them to
\* override: GateArgs <- M17_GateArgs
\* target: P1_HandlerOnlyWhenAuthorized
EXTENDS ToolOperation

M17_GateArgs(a, h) == IF a.st \in {"Approved", "Used"} /\ a.auth = h THEN a.hash ELSE h
=============================================================================
