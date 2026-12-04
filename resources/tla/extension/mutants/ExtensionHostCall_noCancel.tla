---- MODULE ExtensionHostCall_noCancel ----
EXTENDS ExtensionHostCall

MutationNext == Next \/ \E c, id \in Calls: ReadReplyWith(c, id, "value", TRUE, FALSE, TRUE, TRUE)
====
