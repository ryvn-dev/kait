------------------------ MODULE DM5_OverwriteTerminal ------------------------
\* mutant: reconciliation also overwrites a Completed or Failed step
\* override: Reconcilable <- DM5_Reconcilable
\* target: D4_TerminalImmutable
EXTENDS DurableStep

DM5_Reconcilable(s) == step[s].st # "Absent"
=============================================================================
