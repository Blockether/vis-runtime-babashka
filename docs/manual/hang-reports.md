# Babashka worker hang reports

Vis records these reports for sessions pinned to an older Babashka package that
uses the worker protocol. For current packages, check the gateway logs instead.

## When to use

- **A block timed out or a control request failed.** [Find the worker report](#find-the-worker-report).
- **You need to share a report.** [Check the report before sharing](#check-the-report-before-sharing).

## Find the worker report

Look in `~/.vis/logs/YYYY-MM-DD/babashka-<PID>-<time>/hang.json`. The directory date is the
capture date in UTC. The report lists the worker PID, the reason, and the active and last completed
RPC calls.

Vis writes this JSON before it stops the worker after a block timeout or a failed control request.
A block error does not trigger a report. Stopping a Babashka block does not trigger one either.
Vis stops a failed worker to discard the failed block's changes.

## Check the report before sharing

On POSIX, the worker `hang.json` has mode `600`. Other filesystems use the account's inherited
access controls. Review local paths and process details before you share the file.

## See also

- To find gateway and command logs, read [Logs and diagnostics](logging.md).
- To check which runtime started the session, read [Babashka sessions](sessions.md).
