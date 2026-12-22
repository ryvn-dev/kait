------------------------ MODULE DM1_DualGrant ------------------------
\* mutant: acquire ignores a live lease, so two workers hold the run at once
\* override: AcquireOk <- DM1_AcquireOk
\* target: D1_SingleCurrentGrant
EXTENDS DurableStep

DM1_AcquireOk == TRUE
=============================================================================
