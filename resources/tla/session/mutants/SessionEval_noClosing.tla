---- MODULE SessionEval_noClosing ----
EXTENDS SessionEval

MutationNext == Next \/ \E i \in Ids, bounded \in BOOLEAN: AdmitWith(i, bounded, TRUE, FALSE)
====
