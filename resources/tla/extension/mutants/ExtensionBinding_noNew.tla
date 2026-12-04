---- MODULE ExtensionBinding_noNew ----
EXTENDS ExtensionBinding

MutationNext == Next \/ HelloWith(TRUE, FALSE)
====
