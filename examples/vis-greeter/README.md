# Greeting tools

This example declares one tool in `vis-extension.json`. The implementation is in
`babashka/extension.bb`.

Select the Babashka runtime. From this repository root, review the example and install it:

```sh
vis-agent extension install ./examples/vis-greeter --project --trust
```

Start Vis or use `/reload`. Call `@(greeter/greet "Ada")` in a Babashka block.
The result is `Hello, Ada!`.

To list a public copy in Extension Center, submit the GitHub repository URL. Set
**Project folder** to the directory that contains `vis-extension.json`. If the example
is at the repository root, leave the field empty.

For the implementation rules, see [Babashka extension tools](../../docs/extension-tools.md).
