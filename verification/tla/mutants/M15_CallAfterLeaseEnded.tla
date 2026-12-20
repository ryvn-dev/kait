--------------------- MODULE M15_CallAfterLeaseEnded ---------------------
\* mutant: the owner calls the handler after its lease ended
\* The owner does not check its lease before the call.
\* override: LeaseHeld <- M15_LeaseHeld
\* target: P1_HandlerOnlyWhenAuthorized
EXTENDS ToolOperation

M15_LeaseHeld(r) == TRUE
=============================================================================
