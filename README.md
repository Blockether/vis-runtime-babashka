# vis-runtime-babashka

Run Babashka extensions in [Vis](https://github.com/Blockether/vis). This
repository supplies a pinned Babashka interpreter, the extension worker, the
extension SDK, and a package tool. Vis pins a commit of this repository and runs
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

## Test the package

On Linux or macOS, use a package for your platform and run this command from the
repository root:

```sh
target/package/bb --config bb-test.edn test
```

Use Java for the dependency test. On a cold cache, Babashka downloads Clojure
tools and test dependencies. CI also checks all pinned archives without running
their interpreters and validates the built descriptor against the Vis schema at
`UPSTREAM`.

## Layout

- `vis-runtime.json` names the runtime commands and its supported role.
- `src/` holds the runtime sources. `generated/` holds the generated sources. Do
  not edit files in `generated/`. The package is flat: `build-package` copies the
  files from both directories to the package root.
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
  and `generated/extension_ui.bb` supply the extension API. To refresh the
  generated UI source, use a Vis checkout at `UPSTREAM`. From that checkout's
  root, run `clojure -M <this repository>/generate_ui.clj`. It writes
  `generated/extension_ui.bb` in this repository.
- `test/` contains the package tests.

## License

[MIT](LICENSE). The Babashka binary in a built package has its own license.
