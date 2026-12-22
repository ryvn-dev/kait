------------------------ MODULE CM5_CrossBindApproval ------------------------
\* mutant: a write starts under an approval decided for another write of the child
\* override: ApprovedFor <- CM5_ApprovedFor
\* target: C7_OwnApproval
EXTENDS ChildRun

CM5_ApprovedFor(c, k) == \E j \in 1..Calls : appr[c][j] = "approved"
=============================================================================
