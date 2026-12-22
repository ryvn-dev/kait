------------------------ MODULE DM4_RestartStarted ------------------------
\* mutant: a step an earlier grant left Started is started and entered again
\* override: Startable <- DM4_Startable
\* target: D3_AtMostOneEntry
EXTENDS DurableStep

DM4_Startable(s, w) ==
    \/ step[s].st = "Absent"
    \/ step[s].st = "Started" /\ step[s].epoch < grant[w].epoch
=============================================================================
