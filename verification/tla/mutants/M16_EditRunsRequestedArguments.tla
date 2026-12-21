------------------ MODULE M16_EditRunsRequestedArguments -------------------
\* mutant: the approval is checked against the requested arguments and the call runs with them, so a changed approval runs the original call
\* override: RunArgs <- M16_RunArgs
\* override: HashBound <- M16_HashBound
\* target: P10_ApprovalAuthorisesOnlyItsRecordedArguments
EXTENDS ToolOperation

M16_RunArgs(a, h) == h

M16_HashBound(a, h) == a.hash = h
=============================================================================
