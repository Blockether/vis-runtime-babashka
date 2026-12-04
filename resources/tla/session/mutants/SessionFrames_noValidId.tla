---- MODULE SessionFrames_noValidId ----
EXTENDS SessionFrames

MutationNext == Next \/ \E id \in RequestIds: DispatchWith(id, TRUE, FALSE, TRUE, FALSE, TRUE)
====
