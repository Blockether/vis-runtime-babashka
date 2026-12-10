# Babashka extension packages

A Babashka extension binds the tools in `vis-extension.json` to Clojure functions. Vis prepares
its dependencies at install time.

## When to use

- **You need an entry file for a Babashka extension.** [Declare the extension](#declare-the-extension).
- **You edited an installed local package.** [Install a new version](#install-a-new-version).

## Declare the extension

The [Greeter package](https://github.com/Blockether/vis-runtime-babashka/tree/main/examples/vis-greeter)
shows a version 2 JSON declaration. Use this layout at the package root:

```text
greeter/
  vis-extension.json
  babashka/
    bb.edn
    extension.bb
    src/vis_greeter/core.clj
```

Put each handler in `babashka/extension.bb`. Put the namespace after `#` in the `implementations`
locator. This map can contain entries for other runtimes:

```json
{"babashka": "babashka/extension.bb#vis-greeter.core"}
```

Vis replaces `_` with `-` and joins group or callback segments with `--`. For example,
`greetings.say_hello` binds `greetings--say-hello`. Define handlers with `vis/defasync` or `vis/defasync-`.

Write tool IDs, parameters, result schemas, and tool help in `vis-extension.json`. Add
`babashka/bb.edn`. Use `{}` if you have no dependencies or source directories.

Vis reads the declaration at install time without running the script. At activation, the worker
loads the script and checks the handlers. Set `vis-prompt` in the namespace to add text for this
runtime. Vis appends that text to the common `prompt`.

## Install and test the extension

1. Review the package and its dependencies. Install only code you trust.
2. Select Babashka, then run `vis-agent extension install ./greeter --project --trust`.
3. Start Vis or run `/reload`. Run `@(greeter/greet "Ada")` in a Babashka block. The tool returns
   `Hello, Ada!`.

## Install a new version

Vis copies the Babashka files, the manifest, and declared skills to a versioned directory.
An install of the same version reuses the copy. To load local edits:

1. Set a new version in `vis-extension.json` or in the terminal declaration if there is no JSON
   file. If you also support Python, match the version in `pyproject.toml`.
2. Select Babashka. Run `vis-agent extension install ./greeter --project --trust`, then `/reload`.

## See also

- To select this runtime, read [Babashka sessions](sessions.md).
- To share the package or add skills, read [Extending Vis](extending.md).
- For SDK calls and parameter rules, read [Babashka extension tools](https://github.com/Blockether/vis-runtime-babashka/blob/main/docs/extension-tools.md).
