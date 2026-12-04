---- MODULE ExtensionBinding_noTarget ----
EXTENDS ExtensionBinding

MutationNext == Next \/ InvokeWith(FALSE, FALSE)
====
