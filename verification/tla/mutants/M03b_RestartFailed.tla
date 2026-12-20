------------------------ MODULE M03b_RestartFailed ------------------------
\* mutant: a Failed operation may be started again (the Used check is kept)
\* Only the guard that lets an operation reach Executing at most once is
\* dropped. A plain write then runs a second time. The second run checks the
\* same mutant against P2 and must find no violation: with the Used check in
\* place no approval is used twice, which is what M03a takes away. That run
\* is bounded by the constraint, which stops exploring once a plain write or
\* a read reaches Executing a second time; the write that needs approval is
\* not bounded by it.
\* override: StartableStates <- M03b_StartableStates
\* target: P5_OneMoveToExecuting
\* holds: P2_ApprovalOnceForItsBinding
\* constraint: M03b_PlainCallsStartAtMostOnce
EXTENDS ToolOperation

M03b_StartableStates == {"Authorized", "Failed"}

M03b_PlainCallsStartAtMostOnce ==
    \A c \in Calls \ ApprovalWriteCalls : execMoves[OpOf(c)] <= 1
=============================================================================
