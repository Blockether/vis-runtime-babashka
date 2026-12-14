# vis-runtime-babashka

Run Babashka sessions and extensions in [Vis](https://github.com/Blockether/vis). This
repository supplies the session peer, extension worker, SDK, and package tool.
Install Babashka 1.12.214 or later on the host. Vis pins a commit of this repository and runs
`build-package` to include the runtime in its distribution.

## Build a package

Use Bash and `tar`.
Run these commands from the repository root:

```sh
mkdir -p target
./build-package linux-x64 target/package
./build-package --archive linux-x64 target/package-linux-x64.tar.gz
```

Replace `linux-x64` with your platform: `linux-arm64`, `macos-arm64`,
`windows-x64`, or `windows-arm64`. Babashka has no Windows Arm build, so
`windows-arm64` runs the x64 `bb.exe` under emulation. Vis does not support
Intel Macs. The output directory must not exist. The package contains source
and metadata, not the Babashka executable.

## Run sessions

The package runs extensions and sessions on all listed platforms. Old pins keep
their session worker and checkpoint codec.

Session definitions live across blocks. A checkpoint keeps tagged data plus the
source of requires, imports and definitions, and reports the names it cannot
save. Restore runs only those inert forms again, in order, and never a side
effect. A definition whose value is missing is skipped. If an interrupt does not
unwind the eval, Vis retires that process and uses the last committed
checkpoint.

## Write an extension

Use the [Greeter example](examples/vis-greeter) to declare and bind your first tool.
For the binding and package rules, read [Babashka extension tools](docs/extension-tools.md).

## Test the package

Build the package for your platform, then run this command from the root with
system `bb`:

```sh
VIS_BB_TEST_PACKAGE="$PWD/target/package" bb --config bb-test.edn test
```

The dependency tests need a JDK and the Clojure dependency tools. The package
workers do not use a JDK.

To replay the SDK exchanges, use a local Vis checkout with the commit in `UPSTREAM`:

```sh
VIS_CHECKOUT=/path/to/vis bb --config bb-test.edn conformance
```

The replay uses recorded answers. It does not start a gateway or send requests to
one. CI verifies the archive file list and validates wire frames and the descriptor
against `RUNTIME_UPSTREAM`.

## Layout

- `vis-runtime.json` defines the runtime commands, roles, tool description, and prompts.
- `src/` holds the runtime code and the SDK. `build-package` keeps the namespace paths.
- `src/package_tool.clj` reads a JSON request from standard input and writes a JSON
  reply to standard output. `inspect` checks the entry file and function names
  without running the extension. `files` reads classpath paths from the
  extension's `bb.edn`. `prepare` resolves dependencies in `cache_dir` and copies
  artifacts to `out_dir`. The snapshot stays read-only.
- `src/extension_worker.clj` serves the extension protocol over stdin and stdout. It loads
  the extension at `bind`. It reads `prepared.classpath` in order and resolves
  paths relative to the snapshot and artifacts. `classpath.json` is for legacy
  installs.
- `src/extension_bindings.clj` binds extension handlers. `vis` and the `vis.ui`
  namespaces supply the SDK for extensions and Clojure programs.
- When you update `UPSTREAM`, copy `schema/view.json` from the Vis contract at
  that commit to `src/vis/internal/view.json`. The builders read defaults and
  bounds from this file. The replay check verifies the copy.
- `src/session_peer.clj` serves sessions over stdin and stdout. It uses `session_tools.clj` for generic
  invokes and `session_state.clj` for bulk state. `session_results.clj` prints a tool result as a short report — a
  language report, a row per hit or session, a shell exit line with its output — and keeps every
  key of the value. The gateway owns supervision, shells, tasks, and checkpoint scheduling.
- `test/` contains tests for the adapters, package tool, and SDK.

## License

[MIT](LICENSE).
