----------------------- MODULE CM3_ResultBeforeReceipt -----------------------
\* mutant: the root saves the call's result before its child finished with a receipt
\* override: ResultsOf <- CM3_ResultsOf
\* target: C5_ResultHasReceipt
EXTENDS ChildRun

CM3_ResultsOf(c) == IF child[c].st = "absent" THEN {} ELSE Texts
=============================================================================
