---- MODULE SessionFrames_noObject ----
EXTENDS SessionFrames

MutationNext == Next \/ LineFeedWith("not-one-object", FALSE)
====
