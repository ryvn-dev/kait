------------------------ MODULE DM6_IgnoreBinding ------------------------
\* mutant: a recorded outcome is replayed whatever binding the call has
\* override: ReplayOk <- DM6_ReplayOk
\* target: D5_ReplayMatchesBinding
EXTENDS DurableStep

DM6_ReplayOk(s, b) == TRUE
=============================================================================
