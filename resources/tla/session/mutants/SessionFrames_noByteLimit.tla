---- MODULE SessionFrames_noByteLimit ----
EXTENDS SessionFrames

MutationNext == Next \/ ReadByteWith(FALSE)
====
