--------------------- MODULE M09_ReadUnderOtherBinding ---------------------
\* mutant: a Confirmed result is handed back whatever arguments the call has now
\* override: ReadBindingOk <- M09_ReadBindingOk
\* target: P7_ResultReadOnlyUnderItsBinding
EXTENDS ToolOperation

M09_ReadBindingOk(r, h) == TRUE
=============================================================================
