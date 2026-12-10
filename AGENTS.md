# vis-runtime-babashka guidance

This repository owns all Babashka rules for Vis: the interpreter pin, `bb.edn`,
classpath, entry files, handler binding, SDK, and runtime prompt text. Vis knows
only the package descriptor `vis-runtime.json` and the `vis-runtime/1` worker
protocol.

## Invariants

- The runtime is the language only: run a block, keep the session state, show
  values, bind tools, interrupt without losing state. Supervision, tasks, shells,
  checkpoint policy, validation and views belong in the Vis gateway, once for all
  runtimes. Do not add them here.
- No version names (v1, v2) in files, flags, docs or commits. One interface; a
  cutover replaces the old one in the same work.

- Distribution starts at the executable `build-package [--archive] PLATFORM OUTPUT`
  in the repository root. One package serves extensions and sessions. Windows
  supports extensions only.
- Change `vis-runtime.json` `version` if the package payload changes.
- Write SDK functions in `src/vis.clj` and `src/vis/`. Do not generate SDK code.
  The package keeps the namespace paths. Keep the compiled session worker in the
  test fixtures only.
- TLA+ models of the guest side live in `resources/tla/`. `bin/check-tla` checks them;
  the package does not ship them. The Vis repository keeps the host-side models with
  abstract runtime slots. `resources/tla/host/` binds them to this runtime;
  `host-models.lock` pins their Vis commit and digests.
- `UPSTREAM` pins the Vis contract. CI validates the descriptor and replays the SDK exchanges at that pin.

## Checks

- From the root, build a package: `./build-package <platform> target/package`.
  Make the `target` directory first. Use an output path that does not exist.
- Run the package tests: `target/package/bb --config bb-test.edn test`.
- Set `VIS_CHECKOUT` to a Vis checkout with `UPSTREAM`. Run
  `target/package/bb --config bb-test.edn conformance`.
- Use the existing Lazytest suite. Fix check and hook failures; do not skip them.

## Commits

- Use the configured human identity and `type(scope): summary` (less than 72
  characters). Add `Vis-Session: <bare-uuid>` to the commit.
- Use Simplified English in tracked text. Do not write secrets in the repository.
- Push or release only on request.
