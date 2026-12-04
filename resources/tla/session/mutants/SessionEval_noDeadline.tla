---- MODULE SessionEval_noDeadline ----
EXTENDS SessionEval

MutationNext == Next \/ TimeoutWith(FALSE)
====
