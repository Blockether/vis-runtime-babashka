---- MODULE ExtensionBinding_noReady ----
EXTENDS ExtensionBinding

MutationNext == Next \/ BindWith({}, FALSE, {})
====
