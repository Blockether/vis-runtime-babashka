# Session host calls

## Code map

| Model step | Code | Rule |
|---|---|---|
| `Begin`, `Rebind` | `src/session_worker.clj`, `request!`, `bind!` and `bind-tools!`; `src/session_sdk.clj`, `bind-tools!` | The worker admits one block. It changes a tool binding only between blocks. A replacement gets a new binding token. |
| `Prepare` | `src/session_worker.clj`, `host-call!` and `check-call!` | The tool token, dynamic block ID and closing state must permit the call before the worker collects its payload. The worker collects the payload outside the lock. |
| `Send` | `src/session_worker.clj`, `host-call!` and `check-call!` | Check the binding, active block and closing state again under the lock. Check the pending count and frame byte limit. Queue the request and install its ID and promise before releasing the lock. |
| `Abandon` | `src/session_worker.clj`, `host-call!` | A payload or send check can fail without installing a promise. This step drops the prepared call. |
| `Reply` | `src/session_worker.clj`, `reverse-reply!` and `serve!` | A reply beyond the last worker request ID closes the connection. For an issued ID, remove and deliver the pending promise under the lock. If no promise remains, ignore the reply. |
| `End`, `Interrupt`, `HostEOF`, `Drain` | `src/session_worker.clj`, `finish-eval!`, `interrupt!`, `serve!` and `drain!` | End of eval, interrupt and host EOF clear the pending map and release each waiting guest with a fault. |

## Assumptions and bounds

Two blocks can use one tool and two successive binding tokens. At most one
call is preparing a payload, but up to two can wait for a reply. This capacity
represents the code limit of 16. The checker uses three worker request IDs and
omits exhaustion of the 53-bit counter. End of one block and a new block can
occur during preparation. Replies can arrive in either order. The model records
a reply or a drain as the one outcome of each issued request. `noPendingLookup`
records an attempt to deliver without a promise, not successful delivery.

The model assumes complete, valid reply frames and a working output queue. It
omits independent guest future cancellation, payload encoding, byte counts
within the fitting or oversized categories, and host effect ordering. It
checks which guest receives a reply, not whether the host acts exactly once.

## Results

| Property | Mutant |
|---|---|
| `OnlyActiveCanSend` | `noRecheck` removes the second call check after payload preparation. |
| `PendingWithinLimit` | `noPendingLimit` removes the pending count check. |
| `OnlyFittingCallsSend` | `noByteLimit` removes the outgoing call size check. |
| `FutureReplyCloses` | `noIssuedId` removes the check against the last issued ID. |
| `OnlyPendingReceives` | `noPendingLookup` removes the check for a pending promise. |

The baseline also checks `ReplyHasOneOutcome`, `EndDrainsPending` and
`IssuedCallsAccountedFor`. The host call cases in `test/session_worker_test.clj`
exercise reply order, limits, stale guest calls, and drains. Run
`bin/check-tla --only SessionHostCall`.
