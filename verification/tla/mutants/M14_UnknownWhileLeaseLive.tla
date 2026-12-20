-------------------- MODULE M14_UnknownWhileLeaseLive --------------------
\* mutant: another process records Unknown while the owner's lease is live
\* This is the design as it was before the lease: a process that finds the
\* operation Executing records Unknown at once, even when the owner is alive
\* and has not called the handler yet.
\* override: LeaseEnded <- M14_LeaseEnded
\* target: P8_NoEffectAfterUnknown
EXTENDS ToolOperation

M14_LeaseEnded(r) == TRUE
=============================================================================
