# vis-runtime-babashka

Run Babashka sessions and extensions in [Vis](https://github.com/Blockether/vis). This
repository supplies a pinned Babashka interpreter, the session and extension workers, one
SDK, and a package tool. Vis pins a commit of this repository and runs
`build-package` to include the runtime in its distribution.

## Build a package

Use Bash, `curl`, `shasum`, and `tar`. Windows packages also need `unzip`.
Run these commands from the repository root:

```sh
mkdir -p target
./build-package linux-x64 target/package
./build-package --archive linux-x64 target/package-linux-x64.tar.gz
```

Replace `linux-x64` with your platform: `linux-arm64`, `macos-arm64`, or
`windows-x64`. Vis does not support Intel Macs. The output directory must not
exist. The script downloads the interpreter and its license, checks both against
`release.lock`, and puts them in the package. The package root has
`vis-runtime.json` and `bb`. On Windows, the executable name is `bb.exe`.

## Run sessions

The package runs extensions on all listed platforms. It runs sessions on Linux
and macOS. The descriptor disables the session command on Windows.

The runtime owns the policy for block errors. An ordinary guest read or eval
error keeps the error and any output and reports `settled: false`. The gateway
discards changes from that block, starts a new worker on the next block, and
restores the last saved state.

To test the package with a local Vis JVM checkout, prepare that checkout at
`UPSTREAM`. Then run `test/vis_smoke/run VIS_CHECKOUT RUNTIME_PACKAGE` from this
repository. The test uses a temporary runtime store and does not call a model.

## Write an extension

Use the [Greeter example](examples/vis-greeter) to declare and bind your first tool.
For the binding and package rules, read [Babashka extension tools](docs/extension-tools.md).

## Test the package

On Linux or macOS, use a package for your platform and run this command from the
repository root:

```sh
"$PWD/target/package/bb" --config bb-test.edn test
```

The dependency tests need a JDK and the Clojure dependency tools. The package
workers do not use a JDK.

To replay the SDK exchanges, use a local Vis checkout with the commit in `UPSTREAM`:

```sh
VIS_CHECKOUT=/path/to/vis target/package/bb --config bb-test.edn conformance
```

The replay uses recorded answers. It does not start a gateway or send requests to
one. CI also checks all pinned archives and validates the package descriptor.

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
- `src/session_worker.clj` runs session code over `vis-runtime/1`. It saves and
  restores session state and can convert known checkpoints from the old worker.
- `test/` contains the package tests and the old session worker fixture.

## License

[MIT](LICENSE). The Babashka binary in a built package has its own license.
