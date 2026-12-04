---- MODULE SessionFrames_noOperation ----
EXTENDS SessionFrames

MutationNext == Next \/ \E id \in RequestIds: DispatchWith(id, FALSE, FALSE, TRUE, TRUE, FALSE)
====
