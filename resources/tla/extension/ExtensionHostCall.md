# Extension host calls

## Code map

| Model step | Code | Rule |
|---|---|---|
| `Send` | `src/extension_worker.clj`, `serve!` / `host-call` | Only the owner thread can send a service request. It increments its request counter before sending. |
| `NestedCall`, `NoService` | `src/extension_worker.clj`, `serve!` / `host-call` and `dispatch!` | While it waits for a service reply, the owner dispatches a frame that has `op`. A nested handler can return or make its own service request. The inner wait is on top of the outer wait. |
| `Cancel`, `Stop`, `FinishCancelled` | `src/extension_worker.clj`, `serve!` / `dispatch!` and `host-call` | Cancel marks the named call. Stop sets the worker flag. The wait loop checks both before the next read. Returning from a dispatched handler removes its cancel entry in `finally`. |
| `ReadReply`, `HostEOF` | `src/extension_worker.clj`, `serve!` / `host-call` and `read-frame` | A reply without `op` must match the current wait ID. The worker throws on a different ID, a host error, or EOF. Otherwise it reads `value`. There is no check that `value` is present. |

## Assumptions and bounds

The model starts with a bound extension in its first handler. It permits one
nested handler and one service wait per handler. Host replies can name either
ID. While the inner handler waits, a reply for the outer wait is an error for
the inner wait, not a queued reply for later. After cancel or stop, an already
sent service request can remain on the wire. This model checks control before
the next read, not cancellation of a service effect or interruption of an
extension handler that does not make a service call. It does not model guest
exception recovery, partial frames, arbitrary nesting, or writer failures.

The baseline permits replies with a `value` or `error` field. The fault config
also permits an object with only a matching `id`. It uses the same worker
steps: it changes the input, not a code guard.

## Results

| Property | Mutant |
|---|---|
| `OwnerSends` | `noOwner` removes the owner-thread check. |
| `ReplyMatchesWaiter` | `noReplyId` removes the check against the current wait ID. |
| `CancelBeforeRead` | `noCancel` removes the check for the current cancelled call. |
| `StopBeforeRead` | `noStop` removes the stopped flag check. |

The baseline also checks `DistinctWaitIds` and `RequireReplyField`.
`faults/ExtensionHostCall_missingReplyField.cfg` fails `RequireReplyField`: the
extension accepts a reply that has neither `value` nor `error` as a null value.
The protocol reply forms require one of these fields.

To reproduce, start `src/extension_worker.clj` against a local Unix socket with
the normal package files. Send a valid `hello`, bind a tool named `probe` from
`fixture.clj#fixture`, and call it in a tool request with ID 3. Use this file:

```clojure
(ns fixture (:require [vis.extension :as vis]))
(defn probe [] (vis/state-dir))
```

When the worker sends the `state-dir` service request with ID 1, send the line
`{"id":1}`. The worker returns `{"id":3,"value":null}` instead of an error.
This was reproduced with Babashka 1.12.214. No worker code changed.

Run `bin/check-tla --only ExtensionHostCall`.
