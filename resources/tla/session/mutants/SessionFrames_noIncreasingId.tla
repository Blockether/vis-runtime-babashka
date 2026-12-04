---- MODULE SessionFrames_noIncreasingId ----
EXTENDS SessionFrames

MutationNext == Next \/ \E id \in RequestIds: DispatchWith(id, TRUE, FALSE, FALSE, TRUE, TRUE)
====
