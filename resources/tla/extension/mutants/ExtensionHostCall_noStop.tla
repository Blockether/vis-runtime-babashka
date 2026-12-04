---- MODULE ExtensionHostCall_noStop ----
EXTENDS ExtensionHostCall

MutationNext == Next \/ \E c, id \in Calls: ReadReplyWith(c, id, "value", TRUE, TRUE, FALSE, TRUE)
====
