---- MODULE ExtensionHostCall ----
EXTENDS Naturals, Sequences

VARIABLE e

Calls == 1..2
ReplyKinds == {"value", "error", "missing"}
Phases == {"unused", "running", "waiting", "returned"}
Outcomes == {"none", "value", "host-error", "unexpected-id", "invalid-reply", "cancelled", "eof"}

Init == e = [stack |-> <<1>>, phase |-> [c \in Calls |-> IF c = 1 THEN "running" ELSE "unused"],
             nextId |-> 0, waits |-> [c \in Calls |-> 0], cancelled |-> {}, stopped |-> FALSE, eof |-> FALSE,
             outcome |-> [c \in Calls |-> "none"], wrongThread |-> FALSE,
             wrongId |-> FALSE, afterCancel |-> FALSE, afterStop |-> FALSE,
             acceptedMissing |-> FALSE]

TypeOK == /\ e.stack \in {<<>>, <<1>>, <<1, 2>>} /\ e.phase \in [Calls -> Phases]
          /\ e.nextId \in 0..2 /\ e.waits \in [Calls -> 0..2] /\ e.cancelled \subseteq Calls
          /\ e.outcome \in [Calls -> Outcomes]
          /\ \A bit \in {e.stopped, e.eof, e.wrongThread, e.wrongId, e.afterCancel,
                        e.afterStop, e.acceptedMissing}: bit \in BOOLEAN

Current == IF Len(e.stack) > 0 THEN e.stack[Len(e.stack)] ELSE 0
Waiting(c) == c = Current /\ e.phase[c] = "waiting"
CanRead(c) == ~e.stopped /\ c \notin e.cancelled

SendWith(c, owner, checkOwner) ==
    /\ c = Current /\ e.phase[c] = "running"
    /\ ~checkOwner \/ owner
    /\ e' = [e EXCEPT !.phase[c] = "waiting", !.nextId = @ + 1,
                       !.waits[c] = e.nextId + 1, !.wrongThread = @ \/ ~owner]

Send(c) == SendWith(c, TRUE, TRUE)

Return(c, result) == [e EXCEPT !.stack = SubSeq(@, 1, Len(@) - 1),
                               !.phase[c] = "returned", !.outcome[c] = result,
                               !.cancelled = @ \ {c}]

Cancel(c, target) ==
    /\ Waiting(c) /\ CanRead(c) /\ ~e.eof
    /\ e' = [e EXCEPT !.cancelled = @ \cup {target}]

Stop(c) == Waiting(c) /\ CanRead(c) /\ ~e.eof /\ e' = [e EXCEPT !.stopped = TRUE]

FinishCancelled(c) == Waiting(c) /\ ~CanRead(c) /\ e' = Return(c, "cancelled")

NestedCall ==
    /\ Waiting(1) /\ CanRead(1) /\ ~e.eof /\ e.phase[2] = "unused"
    /\ e' = [e EXCEPT !.stack = Append(@, 2), !.phase[2] = "running"]

NoService(c) == c = Current /\ e.phase[c] = "running" /\ e' = Return(c, "value")
HostEOF(c) == Waiting(c) /\ CanRead(c) /\ e' = [Return(c, "eof") EXCEPT !.eof = TRUE]

ReadReplyWith(c, id, kind, checkId, checkCancel, checkStop, checkField) ==
    /\ Waiting(c) /\ ~e.eof
    /\ ~checkCancel \/ c \notin e.cancelled
    /\ ~checkStop \/ ~e.stopped
    /\ LET match == id = e.waits[c]
           use == match \/ ~checkId
           missing == kind = "missing"
           result == CASE ~use -> "unexpected-id"
                       [] missing /\ checkField -> "invalid-reply"
                       [] kind = "error" -> "host-error"
                       [] OTHER -> "value"
       IN e' = [Return(c, result) EXCEPT !.wrongId = @ \/ (~match /\ use),
                                        !.afterCancel = @ \/ c \in e.cancelled,
                                        !.afterStop = @ \/ e.stopped,
                                        !.acceptedMissing = @ \/ (use /\ missing /\ ~checkField)]

ReadReply(c, id, kind) == ReadReplyWith(c, id, kind, TRUE, TRUE, TRUE, TRUE)

Next == \/ \E c \in Calls:
              \/ Send(c) \/ Stop(c) \/ FinishCancelled(c) \/ NoService(c) \/ HostEOF(c)
              \/ \E target \in Calls: Cancel(c, target)
              \/ \E id \in Calls, kind \in ReplyKinds: ReadReply(c, id, kind)
        \/ NestedCall

Spec == Init /\ [][Next]_e

OwnerSends == ~e.wrongThread
ReplyMatchesWaiter == ~e.wrongId
CancelBeforeRead == ~e.afterCancel
StopBeforeRead == ~e.afterStop
RequireReplyField == ~e.acceptedMissing
DistinctWaitIds == \A c, d \in Calls: c # d /\ e.waits[c] # 0 => e.waits[c] # e.waits[d]
====
