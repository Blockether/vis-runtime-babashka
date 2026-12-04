---- MODULE SessionFrames ----
EXTENDS Naturals

VARIABLE f

DefaultLimit == 3
NegotiatedLimit == 2
RequestIds == 0..4
MaxId == 3
LineKinds == {"utf8-error", "bad-json", "not-one-object", "request", "reply"}
Phases == {"read", "request", "closed"}

Init == f = [phase |-> "read", bytes |-> 0, limit |-> DefaultLimit,
             ready |-> FALSE, lastId |-> 0, overflow |-> FALSE,
             parsedInvalid |-> FALSE, oldId |-> FALSE, badId |-> FALSE,
             badOp |-> FALSE]

TypeOK == /\ f.phase \in Phases /\ f.bytes \in 0..(DefaultLimit + 1)
          /\ f.limit \in {DefaultLimit, NegotiatedLimit} /\ f.lastId \in RequestIds
          /\ \A bit \in {f.ready, f.overflow, f.parsedInvalid, f.oldId, f.badId, f.badOp}:
              bit \in BOOLEAN

Close == [f EXCEPT !.phase = "closed", !.bytes = 0]

ReadByteWith(checkLimit) ==
    /\ f.phase = "read" /\ f.bytes <= DefaultLimit
    /\ LET n == f.bytes + 1
       IN f' = IF checkLimit /\ n > f.limit THEN Close
               ELSE [f EXCEPT !.bytes = n, !.overflow = @ \/ n > f.limit]

ReadByte == ReadByteWith(TRUE)

LineFeedWith(kind, checkObject) ==
    /\ f.phase = "read" /\ f.bytes > 0
    /\ f' = CASE kind \in {"utf8-error", "bad-json"} -> Close
              [] kind = "not-one-object" /\ checkObject -> Close
              [] kind = "reply" -> [f EXCEPT !.bytes = 0]
              [] OTHER -> [f EXCEPT !.phase = "request", !.bytes = 0,
                                     !.parsedInvalid = @ \/ kind = "not-one-object"]

LineFeed(kind) == LineFeedWith(kind, TRUE)
EmptyLine == f.phase = "read" /\ f.bytes = 0 /\ f' = Close
InputEOF == f.phase = "read" /\ f' = Close

DispatchWith(id, namedOp, hello, checkIncreasing, checkId, checkOp) ==
    /\ f.phase = "request"
    /\ f' = IF (checkId /\ (id = 0 \/ id > MaxId)) \/ (checkIncreasing /\ id <= f.lastId) \/ (checkOp /\ ~namedOp)
            THEN Close
            ELSE [f EXCEPT !.phase = "read", !.lastId = id,
                           !.ready = @ \/ hello,
                           !.limit = IF ~f.ready /\ hello THEN NegotiatedLimit ELSE @,
                           !.oldId = @ \/ id <= f.lastId,
                           !.badId = @ \/ id = 0 \/ id > MaxId, !.badOp = @ \/ ~namedOp]

Dispatch(id, namedOp, hello) == DispatchWith(id, namedOp, hello, TRUE, TRUE, TRUE)

Next == \/ ReadByte \/ EmptyLine \/ InputEOF
        \/ \E kind \in LineKinds: LineFeed(kind)
        \/ \E id \in RequestIds, namedOp \in BOOLEAN, hello \in BOOLEAN:
               Dispatch(id, namedOp, hello)

Spec == Init /\ [][Next]_f

BytesWithinLimit == ~f.overflow /\ f.bytes <= f.limit
OnlyObjectDispatches == ~f.parsedInvalid
RequestsIncrease == ~f.oldId
RequestHasValidId == ~f.badId
RequestHasOperation == ~f.badOp
HelloSetsLimit == f.ready => f.limit = NegotiatedLimit
====
