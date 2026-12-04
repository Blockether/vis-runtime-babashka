# vis-runtime-babashka guidance

This repository owns all Babashka rules for Vis: the interpreter pin, `bb.edn`,
classpath, entry files, handler binding, SDK, and runtime prompt text. Vis knows
only the package descriptor `vis-runtime.json` and the `vis-runtime/1` worker
protocol.

## Invariants

- Distribution starts at the executable `build-package [--archive] PLATFORM OUTPUT`
  in the repository root. One package serves extensions and sessions. Windows
  supports extensions only.
- Change `vis-runtime.json` `version` if the package payload changes.
- Sources live in `src/`, generated files in `generated/`. Do not edit
  `generated/` by hand. `build-package` copies the shipped code to the package
  root. Keep the compiled session worker in the test fixtures only.
- TLA+ models of the guest side live in `resources/tla/`. `bin/check-tla` checks them;
  the package does not ship them. The Vis repository keeps the host-side models with
  abstract runtime slots. `resources/tla/host/` binds them to this runtime;
  `host-models.lock` pins their Vis commit and digests.
- `UPSTREAM` pins the Vis contract. CI validates the descriptor against that pin.

## Checks

- From the root, build a package: `./build-package <platform> target/package`.
  Make the `target` directory first. Use an output path that does not exist.
- Run the package tests: `target/package/bb --config bb-test.edn test`.
- Use the existing Lazytest suite. Fix check and hook failures; do not skip them.

## Commits

- Use the configured human identity and `type(scope): summary` (less than 72
  characters). Add `Vis-Session: <bare-uuid>` to the commit.
- Use Simplified English in tracked text. Do not write secrets in the repository.
- Push or release only on request.
