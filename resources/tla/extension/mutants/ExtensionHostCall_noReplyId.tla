---- MODULE ExtensionHostCall_noReplyId ----
EXTENDS ExtensionHostCall

MutationNext == Next \/ \E c, id \in Calls: ReadReplyWith(c, id, "value", FALSE, TRUE, TRUE, TRUE)
====
