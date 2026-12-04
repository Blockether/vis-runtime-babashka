---- MODULE ExtensionHostCall_noReplyField ----
EXTENDS ExtensionHostCall

MutationNext == Next \/ \E c, id \in Calls: ReadReplyWith(c, id, "missing", TRUE, TRUE, TRUE, FALSE)
====
