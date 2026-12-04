---- MODULE SessionHostCall_noRecheck ----
EXTENDS SessionHostCall

MutationNext == Next \/ SendWith(FALSE, TRUE, TRUE)
====
