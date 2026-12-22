------------------------ MODULE DM9_LateCompletion ------------------------
\* mutant: a block's outcome is recorded by its starting grant without checking that the grant is still live
\* override: SettleGrantOk <- DM9_SettleGrantOk
\* target: D2_WritesOnlyUnderLiveGrant
EXTENDS DurableStep

DM9_SettleGrantOk(w) == grant[w].held
=============================================================================
