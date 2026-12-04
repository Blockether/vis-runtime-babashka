---- MODULE SessionEval_noIdle ----
EXTENDS SessionEval

MutationNext == Next \/ \E i \in Ids, bounded \in BOOLEAN: AdmitWith(i, bounded, FALSE, TRUE)
====
