----------------------- MODULE M18_SweepWithinGrace ------------------------
\* mutant: the sweep finishes a run as soon as its approvals expired, without the grace period
\* override: ExpiredFor <- M18_ExpiredFor
\* target: P11_SweepEndsOnlyExpiredWaits
EXTENDS ToolOperation

M18_ExpiredFor(a) == a.exp <= clock
=============================================================================
