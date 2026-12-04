---- MODULE SessionEval ----
EXTENDS Naturals, FiniteSets

VARIABLE s

Ids == 1..2
Reasons == {"none", "cancelled", "timeout", "stopped", "host_closed"}
GuestSteps == {"unused", "read", "eval", "next", "result", "returned"}
ReplyKinds == {"none", "settled", "unsettled"}
Init ==
    s = [socket |-> "open", active |-> 0, lastEval |-> 0, admitted |-> {},
         guest |-> [i \in Ids |-> "unused"], closing |-> "none",
         hasLimit |-> FALSE, deadline |-> FALSE, grace |-> FALSE,
         lastFrame |-> FALSE, replies |-> [i \in Ids |-> "none"],
         wrongCancel |-> FALSE, staleFinish |-> FALSE, lateAdmission |-> FALSE,
         earlyTimeout |-> FALSE, earlyFinish |-> FALSE,
         interrupted |-> {}, stopTarget |-> 0]

TypeOK == /\ s.socket \in {"open", "closed"}
          /\ \A id \in {s.active, s.lastEval, s.stopTarget}: id \in Ids \cup {0}
          /\ s.admitted \subseteq Ids /\ s.interrupted \subseteq Ids /\ s.guest \in [Ids -> GuestSteps]
          /\ s.closing \in Reasons /\ s.replies \in [Ids -> ReplyKinds]
          /\ \A bit \in {s.hasLimit, s.deadline, s.grace, s.lastFrame, s.wrongCancel,
                        s.staleFinish, s.lateAdmission, s.earlyTimeout, s.earlyFinish}: bit \in BOOLEAN

AdmitWith(i, bounded, checkIdle, checkClosing) ==
    /\ s.socket = "open" /\ i > s.lastEval
    /\ ~checkClosing \/ s.closing = "none"
    /\ ~checkIdle \/ s.active = 0
    /\ s' = [s EXCEPT !.active = i, !.lastEval = i, !.admitted = @ \cup {i},
                       !.guest[i] = "read", !.hasLimit = bounded, !.deadline = FALSE,
                       !.lateAdmission = @ \/ s.closing # "none"]

Admit(i, bounded) == AdmitWith(i, bounded, TRUE, TRUE)

GuestStep(i, from, to) ==
    /\ s.guest[i] = from
    /\ s' = [s EXCEPT !.guest[i] = to]

Finish(i, why) ==
    [s EXCEPT !.active = 0, !.admitted = @ \ {i},
              !.replies[i] = IF why = "none" THEN "settled" ELSE "unsettled",
              !.lastFrame = why # "none"]

ReturnWith(i, checkOwner) ==
    /\ s.guest[i] = "result"
    /\ LET owner == s.active = i
           after == IF owner THEN Finish(i, s.closing) ELSE s
       IN s' = [after EXCEPT !.guest[i] = "returned",
                               !.staleFinish = @ \/ (~owner /\ ~checkOwner)]

Return(i) == ReturnWith(i, TRUE)

CancelWith(target, checkTarget) ==
    /\ s.socket = "open" /\ s.closing = "none" /\ s.active # 0
    /\ ~checkTarget \/ target = s.active
    /\ s' = [s EXCEPT !.closing = "cancelled", !.interrupted = @ \cup {s.active}, !.wrongCancel = target # s.active]

Cancel(target) == CancelWith(target, TRUE)

DeadlineElapsed ==
    /\ s.active # 0 /\ s.hasLimit /\ ~s.deadline
    /\ s' = [s EXCEPT !.deadline = TRUE]

TimeoutWith(checkDeadline) ==
    /\ s.active # 0 /\ s.closing = "none" /\ s.hasLimit
    /\ ~checkDeadline \/ s.deadline
    /\ s' = [s EXCEPT !.closing = "timeout", !.interrupted = @ \cup {s.active}, !.earlyTimeout = ~s.deadline]

Timeout == TimeoutWith(TRUE)

GraceElapsed ==
    /\ s.active # 0 /\ s.closing \in {"cancelled", "timeout"} /\ ~s.grace
    /\ s' = [s EXCEPT !.grace = TRUE]

ForceWith(checkUnwind) ==
    /\ s.active # 0 /\ s.closing \in {"cancelled", "timeout"}
    /\ ~checkUnwind \/ s.grace
    /\ s' = [Finish(s.active, s.closing) EXCEPT !.earlyFinish = ~s.grace]

Force == ForceWith(TRUE)

Stop ==
    /\ s.socket = "open" /\ s.closing = "none"
    /\ LET after == IF s.active = 0 THEN s ELSE Finish(s.active, "stopped")
       IN s' = [after EXCEPT !.closing = "stopped", !.lastFrame = TRUE, !.stopTarget = s.active,
                            !.interrupted = IF s.active = 0 THEN @ ELSE @ \cup {s.active}]

WriteLast ==
    /\ s.socket = "open" /\ s.lastFrame
    /\ s' = [s EXCEPT !.socket = "closed", !.admitted = {}, !.active = 0]

HostEOF ==
    /\ s.socket = "open"
    /\ s' = [s EXCEPT !.socket = "closed", !.admitted = {}, !.active = 0,
                       !.closing = IF s.active # 0 THEN "host_closed" ELSE @,
                       !.interrupted = IF s.active = 0 THEN @ ELSE @ \cup {s.active}]

Next == \/ \E i \in Ids:
              \/ \E bounded \in BOOLEAN: Admit(i, bounded)
              \/ GuestStep(i, "read", "eval")
              \/ GuestStep(i, "eval", "next")
              \/ GuestStep(i, "next", "read")
              \/ GuestStep(i, "read", "result")
              \/ GuestStep(i, "eval", "result")
              \/ Return(i)
              \/ Cancel(i)
        \/ DeadlineElapsed \/ Timeout \/ GraceElapsed \/ Force \/ Stop \/ WriteLast \/ HostEOF

Spec == Init /\ [][Next]_s /\ WF_s(DeadlineElapsed) /\ WF_s(Timeout)
        /\ WF_s(GraceElapsed) /\ WF_s(Force) /\ WF_s(WriteLast)

OneAdmittedEval == Cardinality(s.admitted) <= 1
NoEvalAfterClosing == ~s.lateAdmission
CancelOnlyTarget == ~s.wrongCancel
OnlyActiveCanFinish == ~s.staleFinish
TimeoutAfterDeadline == ~s.earlyTimeout
ForceAfterUnwind == ~s.earlyFinish
ClosedClearsActive == s.socket = "closed" => s.active = 0 /\ s.admitted = {}
InterruptedResultIsUnsettled ==
    \A i \in s.interrupted: s.replies[i] # "settled"
StopQueuesUnsettledResult == s.stopTarget # 0 => s.replies[s.stopTarget] = "unsettled"
TimedEvalEnds == (s.active # 0 /\ s.hasLimit) ~> (s.active = 0 \/ ~s.hasLimit)
RetirementCloses == (s.closing # "none") ~> (s.socket = "closed")
====
