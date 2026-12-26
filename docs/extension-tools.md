# Babashka extension tools

Put one `vis-extension.json` in the package root. The declaration supplies the tool docs,
parameters, and result schemas. Do not generate the file from the entry code.

The [Greeter declaration](../examples/vis-greeter/vis-extension.json) uses the locator
`babashka/extension.bb#vis-greeter.core`. The path names the entry file. The fragment after `#`
names its namespace. Use local functions. A tool ID such as `greet_user` binds `greet-user`.
A grouped ID such as `people.greet_user` binds `people--greet-user`.
Define each handler with `vis/defasync` or `vis/defasync-` for a private Var. The worker refuses
synchronous handlers at bind.

The fixed text for the model is `prompt` in the declaration. Vis reads it without
starting the extension. For text that changes, bind a `context` callback.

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
  a name that `permissions.env` declares, from the Vis configuration, the
  project's `.env` files or the gateway. `host-env` reads that name from the
  gateway process only. It returns `nil` if there is no value and reports an
  error for an undeclared name.
- `hook-env` returns a map with string keys for the current tool call. It
  includes the changes from the call's hooks and the session scratch variables,
  if available. A `nil` value means to unset the variable. Use the map in the
  shell's `:env` options when the child process needs these changes.
- `state-dir` returns the absolute path to the extension's persistent state.
- `attach-file!` adds an absolute file path to the call. A file over the
  attachment limit stays on disk as a reference. Use `attach-bytes!` for data
  that is not in a file. `notify!` sends a notice to the session.
- `shell!` starts a shell command in the session. The gateway runs it, so it
  outlives the tool call and shows in the session. Options: `:cwd`, `:env`,
  `:args` (literal words after the command), `:id` (a name to find it again),
  `:stdin`, `:is-tty`, `:is-stdin-open`, `:wait` (give it this many seconds to
  end first) and `:timeout` (stop it after this many seconds).
  `:is-jailed true` runs it in the session jail, and `:allow-read-write` then
  adds absolute paths under the scratch directory or a declared grant.
- `run-process!` takes a literal argument vector and the options of `shell!`,
  and waits for the end.
- `shell-wait` takes a shell ID and seconds: zero reads the state now, `nil`
  waits without a limit. A wait that ends first does not stop the shell.
  `shell-attach` finds a shell by ID or start name, or returns `nil`.
  `shell-send!` writes to its input and `shell-cancel!` stops it.
- A shell has `:id`, `:pid`, `:status`, `:exit`, `:stdout` and `:stderr`. The last
  three are `nil` while it runs. `(shell-output id)` reads the whole text so
  far, and `(shell-output id :stderr)` reads the other stream.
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

(vis/defasync- context [env]
  (str "Work in " (get env "session_root") "."))
```

- Slash commands receive `args`, `raw`, `channel`, `session_id`,
  `session_root`, and `project_root`. Return text or a map with `:status`,
  `:title`, `:body`, and `:data`. Use `:status :error` to report a refusal.
- Vis calls `context` before each turn. Return text of at most 16 KiB, or `nil`
  for none. `activation` returns whether to use the extension. Both get the
  same environment fields.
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
