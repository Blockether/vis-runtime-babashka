# Babashka sessions

Babashka runs Clojure blocks in Vis sessions on macOS, Linux, and Windows x64.

## When to use

- **Babashka is not available in a new session.** [Install Babashka](#install-babashka).
- **New sessions must use Babashka.** [Select the session runtime](#select-the-session-runtime).

## Install Babashka

On the release or beta track, run `vis-agent update` to install the runtime adapter.
Install Babashka 1.12.214 or later so `bb` is on `PATH`. The adapter does not
include the interpreter.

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
A path may start with `~` or `~/` to name the home directory. `slurp`, `spit` and
the `clojure.java.io` path functions expand it. The expanded path still needs a
filesystem grant, like every other path.
`vis/ctx` holds the session facts. `filesystem` maps each root ID to its path and
`access` gives the mode of each granted ID. `vis/roots` maps each granted ID to its
path, so a root without a grant never appears. The session root is an ID in
`filesystem`, not a path.
Extension calls return handles. Use
`@handle`, `(vis/gather a b)` or `(vis/cancel handle)` before the block ends.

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
