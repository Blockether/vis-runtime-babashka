---- MODULE SessionHostCall_noPendingLookup ----
EXTENDS SessionHostCall

MutationNext == Next \/ \E id \in Calls: ReplyWith(id, TRUE, FALSE)
====
