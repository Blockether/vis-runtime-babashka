---- MODULE SessionEval_noEvalOwner ----
EXTENDS SessionEval

MutationNext == Next \/ \E i \in Ids: ReturnWith(i, FALSE)
====
