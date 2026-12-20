------------------- MODULE M10_OneOperationIdForTwoCalls -------------------
\* mutant: the operation id encoding is not injective; different calls share one id
\* override: OpOf <- M10_OpOf
\* target: P7_ResultReadOnlyUnderItsBinding
EXTENDS ToolOperation

M10_OpOf(c) == CHOOSE x \in Calls : TRUE
=============================================================================
