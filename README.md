# vis-runtime-babashka

Run Babashka sessions and extensions in [Vis](https://github.com/Blockether/vis). This
repository supplies a pinned Babashka interpreter, the session and extension workers, their
SDKs, and a package tool. Vis pins a commit of this repository and runs
`build-package` to include the runtime in its distribution.

## Build a package

Use Bash, `curl`, `shasum`, and `tar`. Windows packages also need `unzip`.
Run these commands from the repository root:

```sh
mkdir -p target
./build-package linux-x64 target/package
./build-package --archive linux-x64 target/package-linux-x64.tar.gz
```

Replace `linux-x64` with your platform: `linux-arm64`, `macos-arm64`, `macos-x64`,
or `windows-x64`. The output directory must not exist. The script downloads the
interpreter and its license, checks both against `release.lock`, and puts them
in the package. The package root has `vis-runtime.json` and `bb`. On Windows,
the executable name is `bb.exe`.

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

Use Java for the dependency test. On a cold cache, Babashka downloads Clojure
tools and test dependencies. CI also checks all pinned archives without running
their interpreters and validates the built descriptor against the Vis schema at
`UPSTREAM`.

## Layout

- `vis-runtime.json` defines the runtime commands, roles, tool description, and prompts.
- `src/` holds the runtime sources. `generated/` holds the generated sources. Do
  not edit files in `generated/`. `build-package` copies only the shipped files
  to the package root and the prompt files to `session/`.
- `src/package_tool.clj` reads a JSON request from standard input and writes a JSON
  reply to standard output. `inspect` checks the entry file and function names
  without running the extension. `files` reads classpath paths from the
  extension's `bb.edn`. `prepare` resolves dependencies in `cache_dir` and copies
  artifacts to `out_dir`. The snapshot stays read-only.
- `src/extension_worker.clj` serves `vis-runtime/1` over the control socket. It loads
  the extension at `bind`. It reads `prepared.classpath` in order and resolves
  paths relative to the snapshot and artifacts. `classpath.json` is for legacy
  installs.
- `src/extension_bindings.clj` binds extension handlers. `src/extension_sdk.bb`
  and `generated/extension_ui.bb` supply the extension API.
- `src/ui/` holds the Babashka UI templates and naming rules. To generate both UI
  files, run `target/package/bb --classpath src generate_ui.clj` from this
  repository. The command uses the copy of the view schema in `fixtures/vis/`.
  When you update `UPSTREAM`, copy `view.json` from
  `packages/vis-contract/resources/vis-contract/schema/` at that Vis commit.
  Set the commit and SHA-256 digest in `fixtures/vis/view-pin.edn`. CI compares
  the copy with the file at `UPSTREAM`.
- `src/session_worker.clj` runs session code over `vis-runtime/1`. It saves and
  restores session state and can convert known checkpoints from the old worker.
- `test/` contains the package tests and the old session worker fixture.

## License

[MIT](LICENSE). The Babashka binary in a built package has its own license.
