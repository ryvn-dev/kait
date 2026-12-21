----------------------- MODULE M21_ResumeAfterSweep ------------------------
\* mutant: a run the sweep finished is still resumed and its approvals still decided
\* override: RunOpen <- M21_RunOpen
\* target: P11_SweepEndsOnlyExpiredWaits
EXTENDS ToolOperation

M21_RunOpen == TRUE
=============================================================================
