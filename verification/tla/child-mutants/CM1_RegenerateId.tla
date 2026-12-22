-------------------------- MODULE CM1_RegenerateId ---------------------------
\* mutant: a resumed root links its call to a child id of its own making
\* override: LinkIds <- CM1_LinkIds
\* override: Linkable <- CM1_Linkable
\* target: C4_LinkImmutable
EXTENDS ChildRun

CM1_LinkIds == Ids
CM1_Linkable == root.st \in {"calls", "linked"}
=============================================================================
