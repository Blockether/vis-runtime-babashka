---- MODULE ExtensionHostCall_noOwner ----
EXTENDS ExtensionHostCall

MutationNext == Next \/ \E c \in Calls: SendWith(c, FALSE, FALSE)
====
