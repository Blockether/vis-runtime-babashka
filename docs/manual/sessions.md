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
`vis/ctx` holds the session facts, the granted filesystem roots and their modes.
`vis/roots` maps each granted root name to its path. A root without a grant never
appears.
Extension calls return handles. Use
`@handle`, `(vis/gather a b)` or `(vis/cancel handle)` before the block ends.

```clojure
(def build (bash "cargo build" {:wait 0}))
(bash/wait [build] {:timeout 30})
(println (:exit @build))
```

On Windows use `powershell` and `powershell/wait`. The default wait is 10 seconds.
Use `:wait nil` to wait for exit. A wait timeout leaves the command running.
Read output with `(bash/logs build)` or stop it with `(bash/cancel build)`.
For a terminal use `{:tty true :wait 0}` and `(bash/send build text)`.
The gateway also runs `babashka.process` and `clojure.java.shell/sh` with literal arguments.

## Use the standalone command for native builds

To clean the Vis reachability metadata, install standalone Babashka so `bb` is on `PATH`.
Follow [Regenerate the reachability metadata](jvm-native-image.md#regenerate-the-reachability-metadata).

## See also

- To change other settings, read [Configuration](configuration.md).
- To add tools to a session, read [Babashka extension packages](extension-packages.md).
