------------------------ MODULE M11_NoVersionCheck ------------------------
\* mutant: store writes do not compare the version the process read
\* override: CasOk <- M11_CasOk
\* target: P5_OneMoveToExecuting
EXTENDS ToolOperation

M11_CasOk(p) == TRUE
=============================================================================
