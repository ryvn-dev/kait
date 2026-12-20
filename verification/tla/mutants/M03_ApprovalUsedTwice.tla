----------------------- MODULE M03_ApprovalUsedTwice -----------------------
\* mutant: an approval that was already used is accepted again
\* override: Unused <- M03_Unused
\* target: P2_ApprovalOnceForItsBinding
EXTENDS ToolOperation

M03_Unused(a) == a.st \in {"Approved", "Used"}
=============================================================================
