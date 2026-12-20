------------------- MODULE F3_CancelDoesNotStopHandler -------------------
\* finding: without A2, a cancelled handler still lands after Unknown
\* A2 dropped: a handler cancelled at its timeout, or whose process crashed,
\* may still have its effect afterwards, as a request already sent to another
\* system may. The operation is recorded Unknown, then the effect lands. A1 is
\* kept.
\* override: CancelStopsHandler = FALSE
\* target: P8_NoEffectAfterUnknown
EXTENDS ToolOperation
=============================================================================
