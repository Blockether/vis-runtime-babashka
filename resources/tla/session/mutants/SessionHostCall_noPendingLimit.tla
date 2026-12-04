---- MODULE SessionHostCall_noPendingLimit ----
EXTENDS SessionHostCall

MutationNext == Next \/ SendWith(TRUE, FALSE, TRUE)
====
