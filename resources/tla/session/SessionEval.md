# Session evaluation

## Code map

| Model step | Code | Rule |
|---|---|---|
| `Admit` | `src/session_worker.clj`, `request!` and `dispatch!` | The request lock protects `active` and `closing`. The worker rejects an eval if a block is active or the worker is closing. The worker installs the active call before it starts the eval thread. |
| `GuestStep` | `src/session_worker.clj`, `run-block`; `src/session_eval.clj`, `read-block` and `eval-form` | Read a form, evaluate it, then read the next form. End of input returns the last result. A read or eval error can end the block. The model puts result encoding in this path. |
| `Return` and `Finish` | `src/session_worker.clj`, `evaluate!` and `finish-eval!` | Under the lock, only a thread whose request ID equals the active ID can call `finish-eval!`. It clears the active call and queues a result. An interrupted block has `settled: false`, even if the guest returns a value. |
| `Cancel` | `src/session_worker.clj`, `request!` and `interrupt!` | The `call` must equal the active block name. A match queues a cancel reply, marks the worker closing, and interrupts the block. A stale name gets `unknown_call`. |
| `DeadlineElapsed`, `Timeout` | `src/session_worker.clj`, `request!`, `now-ms` and `tick!` | A supplied time limit sets a deadline. An active block without an interrupt gets a timeout only if it has a deadline and the monotonic clock reaches it. |
| `GraceElapsed`, `Force` | `src/session_worker.clj`, `interrupt!` and `tick!` | An interrupt sets an unwind deadline. If the eval thread has not returned, the writer finishes the block only when this deadline expires. |
| `Stop` | `src/session_worker.clj`, `request!` and `finish-eval!` | Stop finishes an active block as unsettled. It queues that result before the final stop reply. With no active block it only queues the final reply. |
| `WriteLast`, `HostEOF` | `src/session_worker.clj`, `writer-loop!` and `serve!` | The writer closes the socket after the last frame. When the reader exits, it interrupts and clears any active block before it closes the socket and waits for the threads. |

## Assumptions and bounds

The model starts after a valid hello. It uses two increasing eval request IDs
and two distinct block names. It uses the same symbol for each ID and its name
but matches the ID for a result and the name for cancel. It does not reuse
block names or check the fields of the eval request.

Each lock operation is one step. The optional block deadline and the unwind
deadline have an elapsed flag, not a millisecond count. The model assumes the
clock advances, the writer can take the lock, and the writer can send a queued
final frame. The liveness checks use weak fairness for these steps and for
`Timeout` and `Force`. They do not prove a wall-clock limit when the socket or
writer is blocked. `admitted` tracks which eval has the active slot, not which
daemon thread is still running. A thread can continue and return after the slot
is cleared. The model does not check thread death, host cleanup, or rollback of
guest changes. `replies` records queued results, not host receipt.

## Results

| Property | Mutant |
|---|---|
| `OneAdmittedEval` | `noIdle` removes the check for an active block. |
| `NoEvalAfterClosing` | `noClosing` removes the check for a closing worker. |
| `CancelOnlyTarget` | `noCancelTarget` removes the block-name check. |
| `OnlyActiveCanFinish` | `noEvalOwner` permits a stale eval thread to call the finish path. |
| `TimeoutAfterDeadline` | `noDeadline` removes the time comparison for timeout. |
| `ForceAfterUnwind` | `noUnwind` removes the time comparison for forced finish. |

The baseline also checks `ClosedClearsActive`, `InterruptedResultIsUnsettled`,
`StopQueuesUnsettledResult`, `RetirementCloses` and `TimedEvalEnds`.
The session control cases in `test/session_worker_test.clj` check these paths
with a real worker. Run `bin/check-tla --only SessionEval`.
