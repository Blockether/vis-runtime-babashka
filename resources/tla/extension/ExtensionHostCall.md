# Extension host calls

## Code map

| Model step | Code | Rule |
|---|---|---|
| `Send` | `src/extension_worker.clj`, `serve!` / `host-call` | Only the owner thread can send a service request. It increments its request counter before sending. |
| `NestedCall`, `NoService` | `src/extension_worker.clj`, `serve!` / `host-call` and `dispatch!` | While it waits for a service reply, the owner dispatches a frame that has `op`. A nested handler can return or make its own service request. The inner wait is on top of the outer wait. |
| `Cancel`, `Stop`, `FinishCancelled` | `src/extension_worker.clj`, `serve!` / `dispatch!` and `host-call` | Cancel marks the named call. Stop sets the worker flag. The wait loop checks both before the next read. Returning from a dispatched handler removes its cancel entry in `finally`. |
| `ReadReply`, `HostEOF` | `src/extension_worker.clj`, `serve!` / `host-call` and `read-frame` | A reply without `op` must match the current wait ID. The worker throws on a different ID, a host error, or EOF. It returns `value` only when that field is present. A reply with neither field gives `invalid_reply`. |

## Assumptions and bounds

The model starts with a bound extension in its first handler. It permits one
nested handler and one service wait per handler. Host replies can name either
ID. While the inner handler waits, a reply for the outer wait is an error for
the inner wait, not a queued reply for later. After cancel or stop, an already
sent service request can remain on the wire. This model checks control before
the next read, not cancellation of a service effect or interruption of an
extension handler that does not make a service call. It does not model guest
exception recovery, partial frames, arbitrary nesting, or writer failures.

The baseline accepts a host value or error and rejects a matching reply that
has neither field. A `value` field can contain null.

## Results

| Property | Mutant |
|---|---|
| `OwnerSends` | `noOwner` removes the owner-thread check. |
| `ReplyMatchesWaiter` | `noReplyId` removes the check against the current wait ID. |
| `CancelBeforeRead` | `noCancel` removes the check for the current cancelled call. |
| `StopBeforeRead` | `noStop` removes the stopped flag check. |
| `RequireReplyField` | `noReplyField` removes the field check. |

The baseline also checks `DistinctWaitIds`. The `noReplyField` mutant removes
the field check and breaks `RequireReplyField`. This models the old behavior:
the extension accepted an ID-only reply as a null value. A socket test in
`test/session_worker_test.clj` now checks both an ID-only reply and a reply with
an explicit null value.

Run `bin/check-tla --only ExtensionHostCall`.
