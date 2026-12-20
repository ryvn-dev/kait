-------------------- MODULE M04_ApprovalUsedAfterExpiry --------------------
\* mutant: the expiry of an approval is not checked
\* override: Live <- M04_Live
\* target: P2_ApprovalOnceForItsBinding
EXTENDS ToolOperation

M04_Live(a) == TRUE
=============================================================================
