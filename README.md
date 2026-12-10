# vis-runtime-babashka

Run Babashka sessions and extensions in [Vis](https://github.com/Blockether/vis). This
repository supplies the session and extension workers, an SDK, and a package tool.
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

Replace `linux-x64` with your platform: `linux-arm64`, `macos-arm64`, or
`windows-x64`. Vis does not support Intel Macs. The output directory must not
exist. The package contains source and metadata, not the Babashka executable.

## Run sessions

The package runs extensions on all listed platforms and sessions on Linux and
macOS. Old pins keep their session worker and checkpoint codec.

Session definitions live across blocks. A checkpoint keeps tagged data and
reports names it cannot save. Functions are not replayed on restore. If an
interrupt does not unwind the eval, Vis retires that process and uses the last
committed checkpoint.

The legacy `test/vis_smoke/run VIS_CHECKOUT RUNTIME_PACKAGE` fixture requires an
old package and a Vis JVM checkout. The session tests below use a fake host.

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
- `src/` holds the worker code and the SDK. `build-package` keeps the namespace paths.
- `src/package_tool.clj` reads a JSON request from standard input and writes a JSON
  reply to standard output. `inspect` checks the entry file and function names
  without running the extension. `files` reads classpath paths from the
  extension's `bb.edn`. `prepare` resolves dependencies in `cache_dir` and copies
  artifacts to `out_dir`. The snapshot stays read-only.
- `src/extension_worker.clj` serves `vis-runtime/1` over the control socket. It loads
  the extension at `bind`. It reads `prepared.classpath` in order and resolves
  paths relative to the snapshot and artifacts. `classpath.json` is for legacy
  installs.
- `src/extension_bindings.clj` binds extension handlers. `vis` and the `vis.ui`
  namespaces supply the SDK for both workers and Clojure programs.
- When you update `UPSTREAM`, copy `schema/view.json` from the Vis contract at
  that commit to `src/vis/internal/view.json`. The builders read defaults and
  bounds from this file. The replay check verifies the copy.
- `src/session_peer.clj` serves sessions. It uses `session_tools.clj` for generic
  invokes and `session_state.clj` for bulk state. The old worker remains in source
  for replay tests; the package does not ship it.
- `test/` contains the fake host tests and old worker fixtures.

## License

[MIT](LICENSE).
