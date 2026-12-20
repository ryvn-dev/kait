---------------------- MODULE M07_AnyApproverDecides ----------------------
\* mutant: the approver rule is not enforced; anyone may decide
\* override: ApproverOk <- M07_ApproverOk
\* target: P2_ApprovalOnceForItsBinding
EXTENDS ToolOperation

M07_ApproverOk(x, a) == TRUE
=============================================================================
