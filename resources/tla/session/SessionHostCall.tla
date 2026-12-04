---- MODULE SessionHostCall ----
EXTENDS Naturals, FiniteSets

VARIABLE h

Blocks == 1..2
Calls == 1..3
Tokens == 1..2
Capacity == 2
EmptyPrep == [block |-> 0, token |-> 0, fits |-> FALSE]

Init == h = [active |-> 0, lastBlock |-> 0, closing |-> FALSE, closed |-> FALSE,
             token |-> 1, prep |-> EmptyPrep, lastId |-> 0, pending |-> {},
             replies |-> {}, faults |-> {}, badAdmission |-> FALSE,
             bigCall |-> FALSE, lostReply |-> FALSE, unissuedReply |-> FALSE]

TypeOK == /\ h.active \in Blocks \cup {0} /\ h.lastBlock \in Blocks \cup {0}
          /\ h.token \in Tokens /\ h.lastId \in Calls \cup {0}
          /\ h.pending \subseteq Calls /\ h.replies \subseteq Calls /\ h.faults \subseteq Calls
          /\ h.prep \in [block: Blocks \cup {0}, token: Tokens \cup {0}, fits: BOOLEAN]
          /\ \A bit \in {h.closing, h.closed, h.badAdmission, h.bigCall, h.lostReply, h.unissuedReply}:
              bit \in BOOLEAN

Begin(b) ==
    /\ ~h.closed /\ ~h.closing /\ h.active = 0 /\ b > h.lastBlock
    /\ h' = [h EXCEPT !.active = b, !.lastBlock = b]

Rebind ==
    /\ ~h.closed /\ ~h.closing /\ h.active = 0 /\ h.token = 1
    /\ h' = [h EXCEPT !.token = 2]

Allowed(block, token) == block = h.active /\ token = h.token /\ ~h.closing

Prepare(block, token, fits) ==
    /\ ~h.closed /\ h.prep = EmptyPrep /\ Allowed(block, token)
    /\ h' = [h EXCEPT !.prep = [block |-> block, token |-> token, fits |-> fits]]

Abandon == h.prep # EmptyPrep /\ h' = [h EXCEPT !.prep = EmptyPrep]

SendWith(checkCall, checkCapacity, checkSize) ==
    /\ ~h.closed /\ h.prep # EmptyPrep /\ h.lastId < 3
    /\ ~checkCall \/ Allowed(h.prep.block, h.prep.token)
    /\ ~checkCapacity \/ Cardinality(h.pending) < Capacity
    /\ ~checkSize \/ h.prep.fits
    /\ h' = [h EXCEPT !.lastId = @ + 1, !.pending = @ \cup {h.lastId + 1},
                       !.prep = EmptyPrep,
                       !.badAdmission = @ \/ ~Allowed(h.prep.block, h.prep.token),
                       !.bigCall = @ \/ ~h.prep.fits]

Send == SendWith(TRUE, TRUE, TRUE)

Drain == [h EXCEPT !.faults = @ \cup h.pending, !.pending = {}]

ReplyWith(id, checkIssued, checkPending) ==
    /\ ~h.closed
    /\ LET known == id <= h.lastId
           waits == id \in h.pending
       IN h' = IF checkIssued /\ ~known THEN [Drain EXCEPT !.active = 0, !.closed = TRUE]
               ELSE [h EXCEPT !.pending = @ \ {id},
                              !.replies = IF waits THEN @ \cup {id} ELSE @,
                              !.unissuedReply = @ \/ ~known,
                              !.lostReply = @ \/ (~waits /\ ~checkPending)]

Reply(id) == ReplyWith(id, TRUE, TRUE)

End == h.active # 0 /\ h' = [Drain EXCEPT !.active = 0, !.closed = h.closing]
Interrupt == h.active # 0 /\ ~h.closing /\ h' = [Drain EXCEPT !.closing = TRUE]
HostEOF == ~h.closed /\ h' = [Drain EXCEPT !.active = 0, !.closed = TRUE]

Next == \/ \E b \in Blocks: Begin(b)
        \/ \E b \in Blocks, t \in Tokens, fit \in BOOLEAN: Prepare(b, t, fit)
        \/ \E id \in Calls: Reply(id)
        \/ Abandon \/ Rebind \/ Send \/ End \/ Interrupt \/ HostEOF

Spec == Init /\ [][Next]_h

OnlyActiveCanSend == ~h.badAdmission
PendingWithinLimit == Cardinality(h.pending) <= Capacity
OnlyFittingCallsSend == ~h.bigCall
FutureReplyCloses == ~h.unissuedReply
OnlyPendingReceives == ~h.lostReply
ReplyHasOneOutcome == h.replies \cap h.faults = {}
EndDrainsPending == (h.active = 0 \/ h.closed \/ h.closing) => h.pending = {}
IssuedCallsAccountedFor == (h.pending \cup h.replies \cup h.faults) = 1..h.lastId
====
