---- MODULE SessionEval_noCancelTarget ----
EXTENDS SessionEval

MutationNext == Next \/ \E i \in Ids: CancelWith(i, FALSE)
====
