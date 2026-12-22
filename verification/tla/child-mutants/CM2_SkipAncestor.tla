-------------------------- MODULE CM2_SkipAncestor ---------------------------
\* mutant: the child writes without checking the lease of the root above it
\* override: RootChecked <- CM2_RootChecked
\* target: C2_AncestorFence
EXTENDS ChildRun

CM2_RootChecked(w) == TRUE
=============================================================================
