---------------------- MODULE M20_SweepWhileExecuting ----------------------
\* mutant: the sweep finishes a run while an operation is Executing
\* override: NotStarted <- M20_NotStarted
\* target: P11_SweepEndsOnlyExpiredWaits
EXTENDS ToolOperation

M20_NotStarted(r) == TRUE
=============================================================================
