------------------------- MODULE M06_RetryUnknown -------------------------
\* mutant: an Unknown operation may be started again, as a retry would
\* override: StartableStates <- M06_StartableStates
\* target: P4_UnknownNeverRetried
EXTENDS ToolOperation

M06_StartableStates == {"Authorized", "Unknown"}
=============================================================================
