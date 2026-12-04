---- MODULE GuestRuntimeIdentity ----
\* The identity of this runtime for the Vis host models. The host models name two
\* abstract runtime slots. This runtime takes slot B. Slot A stands for one other
\* runtime of the same host.
GuestA == "peer"
GuestB == "babashka"
GuestIds == {GuestA, GuestB}

\* The revision stands for an immutable artifact revision, not a worker ID.
GuestPin(runtime, revision) == <<runtime, revision>>
\* vis-runtime-session-preview.json session.state.format_id.
GuestFormat(runtime) == IF runtime = GuestB THEN "vis-babashka-json" ELSE "peer-format"
OtherGuest(runtime) == IF runtime = GuestA THEN GuestB ELSE GuestA
\* A session without a runtime ID gets the other runtime.
DefaultGuest == GuestA
\* The host does not audit the policy of this runtime over RPC before a block.
AuditsPolicyOverRpc(runtime) == runtime = GuestA
\* The host does not save the state of this runtime after a guest error.
CapturesGuestError(runtime) == runtime = GuestA
====
