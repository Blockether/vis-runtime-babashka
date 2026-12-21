# Babashka sessions

Babashka runs Clojure blocks in Vis sessions on macOS, Linux, and Windows x64.

## When to use

- **Babashka is not available in a new session.** [Install Babashka](#install-babashka).
- **New sessions must use Babashka.** [Select the session runtime](#select-the-session-runtime).

## Install Babashka

On the release or beta track, run `vis-agent update` to install the runtime adapter.
Install Babashka 1.12.214 or later so `bb` is on `PATH`. The adapter does not
include the interpreter.

A Babashka runtime that does not bundle `bb` needs it on the gateway machine. On macOS, install
it with `brew install borkdude/brew/babashka`. On Windows, use `scoop install babashka` or
`winget install Babashka.Babashka`. On Linux, see [Babashka](https://babashka.org).
To choose a specific executable, set its absolute path in `~/.vis/config.yml`:

```yaml
runtime_settings:
  bb:
    interpreter: /opt/homebrew/bin/bb
```

This setting is machine-only. Without it, Vis tries `PATH` first. On macOS and Linux it then
tries `/opt/homebrew/bin`, `/usr/local/bin` and `~/.local/bin`. On Windows it checks the Scoop and
WinGet install locations. Vis skips versions older than the runtime package requires. Run
`vis-agent doctor` with the Babashka runtime selected to see the version and path. Replacing
`bb` with a different version requires a new approval for extensions that use it.

## Inspect a project tool

Use `@(py/repl_status {:cwd "."})` for one call or
`(gather (py/repl_status) (rs/repl_status))` for two independent calls.
Run `(clojure.repl/source rs/check)` to read a tool signature and its help.
The generated form uses `...` for the host implementation.
Read `(get vis/ctx "budget")` for the current context budget.

## Select the session runtime

Run `vis-agent set runtime babashka` to set the machine default in `~/.vis/state.yml`. Run
`vis-agent set runtime` to see the current runtime and its source.

Set `runtime: babashka` in the project `vis.yml` to override the machine default. To override
both settings for one start, put `--runtime` before the command:

```bash
vis-agent --runtime babashka tui
```

Existing sessions keep the runtime they started with.

## Call tools

Call session tools directly with `(show path)`, `(grep query)` or `(read-session id)`.
`slurp` and `spit` treat `~` as a literal directory name. To expand it, load
`(require '[babashka.fs :as fs])` and use `(fs/expand-home "~/notes.txt")`.
The session sets `user.home` from `HOME` before the first block.
The file must be inside a granted root.

The gateway validates the session facts. `vis/ctx` holds the full snapshot.
For each ID with mode `read-only` or `read-write` in `access.filesystem`,
`vis/roots` maps that ID to `filesystem[id].path`. Each configure replaces the
previous grants. Neither `session.root` nor the working directory grants access.

Extension calls return handles. Use
`@handle`, `(gather a b)` or `(vis/cancel handle)` before the block ends.

```clojure
(def build (bash "cargo build" {:wait 0}))
(bash/wait [build] {:timeout 30})
(println (:exit @build))
```

On Windows use `powershell` and `powershell/wait`. The default wait is 10 seconds.
Use `:wait nil` to wait for exit. A wait timeout leaves the command running.
Read output with `(bash/logs build {:offset 0})`: it returns one page as a map with
`:text`, `:offset`, `:next_offset` and `:is_eof`. Read the next page at its
`:next_offset`, and pick a stream with `{:stream :err}`. Stop the command with
`(bash/cancel build)`.
`(bash/list)` gives the IDs of the tasks that this session can still reach.
Pass one keyword map to select a page. For example,
`(bash/list {:summary true :status :running :offset 10 :limit 10})` skips the first
ten running tasks and returns up to ten more. Each summary has `id`, `status`,
`started_at` and `exit`. Omit `:summary` or set it to `false` for IDs.

The gateway checks the options and filters by `:status` first. Use `:running` or
`:finished`, or omit the filter for both. The `:offset` is a nonnegative integer
that counts matching tasks to skip. The `:limit` is a positive integer that caps
the number returned. On Windows use `powershell/list`.

`(bash/get "t307")` returns the handle of one task without waiting.
`(bash/remove "t307")` drops the record and the log of a finished task and refuses a
live one.
For a terminal use `{:tty true :wait 0}` and `(bash/send build text)`.
The gateway also runs `babashka.process` and `clojure.java.shell/sh` with literal arguments.

## Use the standalone command for native builds

To clean the Vis reachability metadata, install standalone Babashka so `bb` is on `PATH`.
Follow [Regenerate the reachability metadata](jvm-native-image.md#regenerate-the-reachability-metadata).

## See also

- To change other settings, read [Configuration](configuration.md).
- To add tools to a session, read [Babashka extension packages](extension-packages.md).
