---- MODULE ExtensionBinding_noLocalFile ----
EXTENDS ExtensionBinding

MutationNext == Next \/ BindWith({"file"}, TRUE, {"file"})
====
