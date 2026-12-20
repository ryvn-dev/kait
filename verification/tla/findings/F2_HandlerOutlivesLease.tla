--------------------- MODULE F2_HandlerOutlivesLease ---------------------
\* finding: without A1, a slow handler outlives its lease and lands after Unknown
\* A1 dropped: the handler's timeout may end after the owner's lease does, so
\* the call can still be running when the lease ends. Another process then
\* records Unknown, and the handler's effect lands afterwards. A2 is kept.
\* override: TimeoutWithinLease = FALSE
\* target: P8_NoEffectAfterUnknown
EXTENDS ToolOperation
=============================================================================
