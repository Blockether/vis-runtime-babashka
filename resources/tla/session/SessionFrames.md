# Session frames

## Code map

| Model step | Code | Rule |
|---|---|---|
| `ReadByte` | `src/session_worker.clj`, `read-frame!` | Check the byte count without the line feed before appending raw bytes to the buffer. A line at the limit is permitted. |
| `LineFeed`, `EmptyLine` | `src/session_worker.clj`, `read-frame!` | Decode UTF-8 and read at most two JSON values. Require one object. Invalid UTF-8 or JSON, an empty line, and a line with an incorrect number or type of values do not reach dispatch. |
| `InputEOF` | `src/session_worker.clj`, `read-frame!` and `serve!` | With no partial line, EOF ends the loop. With a partial line, EOF raises `invalid_frame`. Both paths close the socket. |
| `Dispatch` | `src/session_worker.clj`, `serve!`, `id?` and `name?` | A request ID must be a positive integer of at most 53 bits and greater than the last request ID. The operation must be a nonblank string within the name limit. After dispatch, the request ID becomes the last ID. Frames with `value` or `error` use `reverse-reply!` without changing the last request ID. |
| `Dispatch` (accepted hello) | `src/session_worker.clj`, `request!` | Only a valid session hello can set the limit. The worker takes the smaller of the requested limit and `max-frame`. The next read uses the new value. |

## Assumptions and bounds

Byte counts stand for raw bytes, not code points. A single-byte step replaces
the read of a chunk. Limits 3 and 2 represent the default limit and a smaller
negotiated limit. IDs 1 to 3 stand for valid IDs, 0 is not positive, and 4
stands for an integer beyond the limit. The parser result is an input category:
the model does not implement JSON or UTF-8. An accepted hello represents the
result of the real validation, not every request with `op` equal to `hello`.
Guest service replies that do not fail validation return to the same reader
state without changing the last request ID. `SessionHostCall` covers reply
IDs. This model does not check payload shape, outbound frames, or the writer
queue.

## Results

| Property | Mutant |
|---|---|
| `BytesWithinLimit` | `noByteLimit` skips the byte limit check. |
| `OnlyObjectDispatches` | `noObject` skips the check for one JSON object. |
| `RequestsIncrease` | `noIncreasingId` skips the check against the last request ID. |
| `RequestHasValidId` | `noValidId` skips `id?`. |
| `RequestHasOperation` | `noOperation` skips `name?` for the operation. |

The baseline also checks `HelloSetsLimit`. The frame cases in
`test/session_worker_test.clj` cover malformed input, invalid UTF-8, repeated
IDs and the negotiated limit. Run `bin/check-tla --only SessionFrames`.
