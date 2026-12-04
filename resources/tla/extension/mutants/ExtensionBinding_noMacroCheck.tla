---- MODULE ExtensionBinding_noMacroCheck ----
EXTENDS ExtensionBinding

MutationNext == Next \/ BindWith({"macro"}, TRUE, {"macro"})
====
