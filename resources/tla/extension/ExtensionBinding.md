# Extension binding

## Code map

| Model step | Code | Rule |
|---|---|---|
| `Hello` | `src/extension_worker.clj`, `serve!` / `dispatch!` | Accept an extension hello with protocol version 1 only at level `new`. Move to `ready`. |
| `Bind` | `src/extension_worker.clj`, `serve!` / `dispatch!` | Allow bind only at level `ready`. Publish the exports and change to `bound` only after `bind!` returns. An exception gives an error reply. |
| `Bind` (`locator`) | `src/extension_bindings.clj`, `locator` | Require an entry with a valid namespace and a canonical file path in the package root. |
| `Bind` (`classpath`) | `src/extension_bindings.clj`, `bind!` | Each prepared classpath entry must exist in the package root. |
| `Bind` (`var`, `macro`, `function`, `file`) | `src/extension_bindings.clj`, `bind!` / `resolve!` | An exported handler must resolve to a var that is not a macro, holds a function, and has the entry file in its metadata. |
| `Invoke` | `src/extension_worker.clj`, `serve!` / `dispatch!` and `apply-tool` | Select the tools or callbacks table by kind. Require level `bound` and a handler for the target in that table. Call it with the arguments. |

## Assumptions and bounds

One extension worker moves through three levels. A lookup either finds a
handler in the selected table or does not. This covers an unknown kind and a
name that exists only in the other table. A failed bind leaves the level and
published exports unchanged. This does not mean that loading a file or adding
a classpath entry has no effects before failure. File loading, handler argument
conversion, optional callbacks, and host calls are not part of this model.
The content of each binding check is abstract. The model checks the gating
of publication and invocation, not the file system, macros, or class loading.

## Results

| Property | Mutant |
|---|---|
| `HelloOnlyOnce` | `noNew` removes the level check for hello. |
| `BindOnlyFromReady` | `noReady` removes the level check for bind. |
| `BindLocalHandler` | `noLocalFile` removes the handler file check. |
| `BindFunctionNotMacro` | `noMacroCheck` removes the macro check. |
| `InvokeOnlyBoundTarget` | `noTarget` removes the handler presence check. The model records the attempt to call the missing handler. |

The baseline also checks `BindValidLocator` and `BindValidClasspath`. Run
`bin/check-tla --only ExtensionBinding`.
