---- MODULE SessionHostCall_noIssuedId ----
EXTENDS SessionHostCall

MutationNext == Next \/ \E id \in Calls: ReplyWith(id, FALSE, TRUE)
====
