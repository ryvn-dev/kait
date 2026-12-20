------------------- MODULE M02_ApprovalForOtherArguments -------------------
\* mutant: accept an approval given for a different arguments hash
\* override: HashBound <- M02_HashBound
\* target: P2_ApprovalOnceForItsBinding
EXTENDS ToolOperation

M02_HashBound(a, h) == TRUE
=============================================================================
