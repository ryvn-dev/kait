--------------------- MODULE M03a_RestartReusesApproval ---------------------
\* mutant: a Failed operation may be started again, and a used approval is accepted again
\* Two guards are dropped together: the one that lets an operation reach
\* Executing at most once (only Authorized is startable), and the Used check.
\* Once an operation can be started twice, the Used state is what keeps its
\* approval to one use; without it the approval authorises the second run.
\* override: StartableStates <- M03a_StartableStates
\* override: Unused <- M03a_Unused
\* target: P2_ApprovalOnceForItsBinding
EXTENDS ToolOperation

M03a_StartableStates == {"Authorized", "Failed"}

M03a_Unused(a) == a.st \in {"Approved", "Used"}
=============================================================================
