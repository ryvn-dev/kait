------------------------ MODULE DM2_MissingEpoch ------------------------
\* mutant: the start records no epoch, so a step reads as started by an earlier grant
\* Every start records epoch 0. The grant that started a step and left it
\* Started can then reconcile its own step while it is still live, as if a
\* later grant did, and its block may still be running.
\* override: RecordedEpoch <- DM2_RecordedEpoch
\* target: D6_NoPrematureReconcile
EXTENDS DurableStep

DM2_RecordedEpoch(w) == 0
=============================================================================
