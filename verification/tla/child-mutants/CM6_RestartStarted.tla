------------------------- MODULE CM6_RestartStarted --------------------------
\* mutant: a write a crash left started is started and entered again
\* override: Startable <- CM6_Startable
\* target: C3_AtMostOneEntry
EXTENDS ChildRun

CM6_Startable(c, k) == write[c][k] # "completed"
=============================================================================
