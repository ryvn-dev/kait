------------------------ MODULE DM3_RenewAtEquality ------------------------
\* mutant: a renewal at the lease end extends it, although equality expires
\* override: RenewLive <- DM3_RenewLive
\* target: D1_SingleCurrentGrant
EXTENDS DurableStep

DM3_RenewLive(w) == clock <= lease.until
=============================================================================
