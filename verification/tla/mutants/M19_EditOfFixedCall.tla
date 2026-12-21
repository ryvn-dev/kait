------------------------ MODULE M19_EditOfFixedCall ------------------------
\* mutant: an approver may change the arguments of a call whose tool does not allow it
\* override: EditableCalls = {}
\* override: MayEdit <- M19_MayEdit
\* target: P10_ApprovalAuthorisesOnlyItsRecordedArguments
EXTENDS ToolOperation

M19_MayEdit(o) == TRUE
=============================================================================
