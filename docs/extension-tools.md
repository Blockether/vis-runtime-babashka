# Babashka extension tools

Put one `vis-extension.json` in the package root. The declaration supplies the tool docs,
parameters, and result schemas. Do not generate the file from the entry code.

The [Greeter declaration](../examples/vis-greeter/vis-extension.json) uses the locator
`babashka/extension.bb#vis-greeter.core`. The path names the entry file. The fragment after `#`
names its namespace. Use local functions. A tool ID such as `greet_user` binds `greet-user`.
A grouped ID such as `people.greet_user` binds `people--greet-user`.
Define each handler with `vis/defasync` or `vis/defasync-` for a private Var. The worker refuses
synchronous handlers at bind.

Set `vis-prompt` to add text for Babashka. The worker returns that text at bind time.
Vis appends the text to the common `prompt` in the declaration.

Vis passes required parameters by position in contract order. If the tool has
optional parameters, Vis always passes one final map. It uses hyphenated
keywords, for example `"is_formal"` in the contract becomes `:is-formal` in
Babashka. Vis adds the declared default for an omitted option. If the option
has no default, Vis leaves its key out of the map.

Return EDN data. Vis converts it to JSON and checks it against the tool's
`result` schema. To share a result schema, set it once in the package's `$defs`.
Use `{"$ref": "#/$defs/Greeting"}` to refer to the `Greeting` schema.
Keyword map keys use snake_case in JSON. String keys do not
change. To report a tool error, throw `(ex-info "Your message" {})`. Vis reports
that message to the caller.

## Host services

Require `[vis :as vis]` in the extension namespace. The worker binds the host
context for each tool or callback. Use host functions only while that call is active.

Extensions that require `vis.extension` must change the import to `vis`. Use
`vis.ui` and namespaces such as `vis.ui.table` to build views.

Use `vis/gateway-request!` for a route that the gateway admits to the extension.
A Clojure program can make the same call with an explicit client from
`vis/gateway`. Pass the URL and the client headers as options. An explicit client
also accepts `:as :stream`. Read events with `vis/events` and close the response
stream after use.

Use these functions to call the host:

- `caller` returns `:session-id`, `:turn`, and `:is-child` for the calling session.
- `session-root` returns the absolute root path of the session, or `nil` if the
  session has no root. Use it to resolve relative paths. Do not use the worker
  directory.
- `vc-files` returns the absolute paths under the session root that Git tracks
  or does not ignore, or `nil` if Vis cannot list them.
- `temp-dir` returns a directory in the session scratch area. The jail permits
  access to this area. Repeated calls in one tool call return the same path.
  Vis removes the directory when the tool call ends. Use `state-dir` for the
  pipes or other files that a persistent runtime needs across tool calls.
- `ask!` accepts `:prompt`, optional `:title`, and optional `:is-masked`. It
  returns `{:status :answered :value text}` or `{:status :cancelled :value nil}`.
  Set `:is-confirmation true` to show Continue and Stop without a text field.
  A submitted confirmation has `:value true`. Set `:timeout` in seconds to limit the wait.
  Do not print, store, or return a masked answer. It is for use in the trusted
  extension only.
- `setting` reads a setting declared in the extension contract. `getenv` reads
  the effective value of a declared environment name. `host-env` reads that
  name from the host process only. It returns `nil` if the host has no value
  and reports an error for an undeclared name. It does not read `.env`
  files or configured environment sources.
- `config` reads an effective Vis config value. It accepts the strings
  `"python.environment"` (`"project"` or `"shared"`) and
  `"python.dependency_sync"` (`"auto"` or `"never"`). Other keys are not available.
- `hook-env` returns a map with string keys for the current tool call. It
  includes the changes from the call's hooks and the session scratch variables,
  if available. A `nil` value means to unset the variable. Use the map in the
  shell's `:env` options when the child process needs these changes.
- `state-dir` returns the absolute path to the extension's persistent state.
- `attach-file!` adds an absolute file path to the call. A file over the
  attachment limit stays on disk as a reference. Use `attach-bytes!` for data
  that is not in a file. `notify!` sends a notice to the session.
- `run-process!` runs a literal argument vector in the session jail with one
  output stream. Its `:timeout` stops the process after that many seconds.
  `shell!` starts a managed shell in the same jail. Its options include `:cwd`,
  `:env`, `:read-only`, `:read-write`, `:shell-id`, `:wait` (the initial wait in
  seconds, at most 30) and `:timeout` (stop the process after that many
  seconds). Give absolute paths for
  both grant options. Use `:read-only` for an extension toolchain. Vis checks
  these paths as it checks Python extension read grants. The jail's deny rules
  still apply. Do not select grant paths from tool inputs. A wait that ends
  before the shell exits does not stop it.
- `shell-wait` takes an owned shell ID and seconds. Use zero to read its current
  state. `shell-attach` returns a live owned shell or `nil`. `shell-cancel!`
  stops an owned shell. A shell snapshot includes `:id`, `:exit`, `:stdout`,
  `:stderr` and `:status`. `:exit`, `:stdout` and `:stderr` are `nil` while the
  shell runs. `(shell-output id)` reads the whole text so far, and
  `(shell-output id :stderr)` reads the other stream. Vis stops owned shells
  when it closes the extension scope. Do not start a process outside the jail
  as a fallback.
- `speech!` takes an operation and an options map. The operations are `:voices`,
  `:speak`, `:transcribe`, `:add-voice`, `:update-voice`, and `:remove-voice`.
  Use `:base64` for audio data. Speech uses the gateway's speech engines.

A tool call has no fixed deadline. When the person stops a call, Vis stops the
worker and the processes that the call started.

## Package paths

Put source files on the `:paths` in `babashka/bb.edn`. The Babashka worker reads
those paths. It loads only the package source and prepared dependency paths. It
does not download dependencies or run tasks. The installer records prepared
paths as absolute paths in `classpath.json`. Each path must stay in the installed
package.

## Callbacks

Add callback rows to `vis-extension.json`. Bind by callback ID. For example,
`slash_commands/greet` binds `slash-commands--greet`. A handler takes one map with string keys.

```clojure
(vis/defasync- slash-commands--greet [event]
  (let [[person] (get event "args")]
    {:title (str "Hello, " person "!")}))

(vis/defasync- hooks--check-block [event]
  (let [[block] (get event "args")]
    (when (= "(println :draft)" (get block "code"))
      {:marker :block :reason "Use a final value, not the draft marker."})))

(vis/defasync- prompt [env]
  (str "Work in " (get env "session_root") "."))
```

- Slash commands receive `args`, `raw`, `channel`, `session_id`,
  `session_root`, and `project_root`. Return text or a map with `:status`,
  `:title`, `:body`, and `:data`. Use `:status :error` to report a refusal.
- `:context {:fn #'context-data}` returns a map to merge into the model's
  session data. `:activation {:fn #'active}` returns whether to use the
  extension. Both get the same environment fields as the prompt. A prompt
  returns text; its audience is `:all`, `:leader`, or `:subagent`.
- Operation hooks use `:before` or `:after`. A synchronous `:before` hook can
  allow a call with `nil`, block it with `{:marker :block :reason "..."}`, or
  add variables with `{:marker :env :env {"NAME" "value"}}`. An `:after` hook
  also gets `result`; its return does not change it. Set `:async? true` to
  observe without waiting. The `:fs/access` gate is synchronous and refuses
  access if the hook fails.
- A `:turn.answer/validate` hook gets the candidate in `answer`. Return `nil`
  to accept, or `{:reject true :message "..."}` to ask the model to correct
  it. A `:session_provider_kickoff` hook can return
  `{:llm-headers {"Header-Name" "value"}}`. Lifecycle hooks take no `:ops`.
