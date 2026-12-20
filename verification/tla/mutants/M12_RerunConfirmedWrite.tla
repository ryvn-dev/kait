---------------------- MODULE M12_RerunConfirmedWrite ----------------------
\* mutant: a resumed Confirmed write may be started again
\* override: StartableStates <- M12_StartableStates
\* target: P3_ConfirmedWriteNeverRunsAgain
EXTENDS ToolOperation

M12_StartableStates == {"Authorized", "Confirmed"}
=============================================================================
