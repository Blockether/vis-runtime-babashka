# Babashka sessions

Babashka runs Clojure blocks in Vis sessions. The bundled package supports sessions on macOS and Linux.

## When to use

- **Babashka is not available in a new session.** [Install the bundled runtime](#install-the-bundled-runtime).
- **New sessions must use Babashka.** [Select the session runtime](#select-the-session-runtime).

## Install the bundled runtime

On the release or beta track, run `vis-agent update`. This command installs the bundled Babashka
runtime. On Windows, the runtime supports extensions but not sessions.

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

A bound tool starts a request and returns a handle. Use `@(vis/show path)` to read
its reply. Use `(vis/gather (vis/show a) (vis/show b))` for independent requests.
Gather returns replies in argument order. Deref a call before starting another
that needs its result or effects. Deref, gather, or cancel each call before the
block ends. `(vis/cancel handle)` drops the local reply; it does not undo work on
the host.

## Use the standalone command for native builds

To clean the Vis reachability metadata, install standalone Babashka so `bb` is on `PATH`.
Follow [Regenerate the reachability metadata](jvm-native-image.md#regenerate-the-reachability-metadata).

## See also

- To change other settings, read [Configuration](configuration.md).
- To add tools to a session, read [Babashka extension packages](extension-packages.md).
