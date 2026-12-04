---- MODULE SessionHostCall_noByteLimit ----
EXTENDS SessionHostCall

MutationNext == Next \/ SendWith(TRUE, TRUE, FALSE)
====
