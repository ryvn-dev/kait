------------------------ MODULE DM8_SkipCas ------------------------
\* mutant: store writes do not compare the run version the worker read
\* override: CasOk <- DM8_CasOk
\* target: D7_VersionCas
EXTENDS DurableStep

DM8_CasOk(w) == TRUE
=============================================================================
