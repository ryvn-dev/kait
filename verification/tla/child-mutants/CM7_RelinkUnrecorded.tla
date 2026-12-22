------------------------ MODULE CM7_RelinkUnrecorded -------------------------
\* mutant: a resumed root that did not record its child as created links the call to a new one
\* override: LinkIds <- CM7_LinkIds
\* override: Linkable <- CM7_Linkable
\* target: C1_OneChild
EXTENDS ChildRun

CM7_LinkIds == Ids
CM7_Linkable == root.st = "calls" \/ (root.st = "linked" /\ ~root.created)
=============================================================================
