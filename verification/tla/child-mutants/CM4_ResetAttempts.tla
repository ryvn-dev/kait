-------------------------- MODULE CM4_ResetAttempts --------------------------
\* mutant: a child resumed after a crash counts its model attempts from zero
\* override: AttemptsNow <- CM4_AttemptsNow
\* target: C6_AttemptsKept
EXTENDS ChildRun

CM4_AttemptsNow(c) == IF crashes > 0 THEN 0 ELSE child[c].attempts
=============================================================================
