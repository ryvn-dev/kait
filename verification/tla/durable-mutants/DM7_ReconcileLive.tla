------------------------ MODULE DM7_ReconcileLive ------------------------
\* mutant: an operator reconciles a started step without a fresh grant, while the starting grant may be live
\* override: ReconcileGrantOk <- DM7_ReconcileGrantOk
\* target: D6_NoPrematureReconcile
EXTENDS DurableStep

DM7_ReconcileGrantOk(s, w) == TRUE
=============================================================================
