;; Generated from the view schema.
(ns session-ui-naming (:require [cheshire.core :as json] [clojure.string :as str]))
(def descriptor (json/parse-string "{\"naming\":{\"default_namespace\":\"vis\",\"separator\":\"/\",\"id_separator\":\".\",\"qualified_wire_separator\":\"_\",\"wire_namespace_replacements\":{\"-\":\"_\",\"!\":\"\",\"?\":\"\"},\"wire_predicate_prefix\":\"is_\",\"names\":{\"mcp_bind\":\"vis/mcp!\",\"mcp_call\":\"vis/mcp-call\",\"mcp_prompts\":\"vis/mcp-prompts\",\"mcp_prompt\":\"vis/mcp-prompt\",\"next_page\":\"vis/next-page\",\"read_attachment\":\"vis/read-attachment\",\"show_attachment\":\"vis/show-attachment\",\"wait_first\":\"vis/wait-first\"},\"builtin_namespaces\":{\"ui\":\"vis.ui\"}},\"generic_call\":\"({name} …)\",\"spelling\":{\"ls_continue\":\"(vis/ls … {%s})\",\"sequence_separator\":\" \",\"option_assignment\":\":%s %s\",\"quotes\":[\"\\\"\"],\"false\":\"false\",\"grep_continue\":\"(vis/grep {… :offset %s})\",\"true\":\"true\",\"pair_separator\":\" \",\"map_separator\":\", \",\"nil\":\"nil\",\"option_name\":\":%s\"},\"catalog_help\":\"Use (vis/doc 'namespace/tool) to read a contract.\",\"extension_binding\":{\"keywords\":true},\"bindings\":{\"tools\":{\"symbol_items\":true},\"apropos\":{\"keyword_items\":true}},\"examples\":{\"ls\":\"(vis/ls paths {:depth 2 :limit 30})\",\"tools\":\"(vis/tools)\",\"cancel\":\"(vis/cancel handle)\",\"pages\":\"(vis/pages page 5)\",\"grep\":\"(vis/grep {:query q})\",\"send\":\"(vis/send handle {:text input :is_enter true})\",\"mcp_bind\":\"(vis/mcp! server)\",\"show_attachment\":\"(vis/show-attachment target)\",\"mcp_call\":\"(vis/mcp-call server tool args)\",\"snapshot\":\"(vis/snapshot handle)\",\"mcp_prompt\":\"(vis/mcp-prompt server name args)\",\"ui.events\":\"(vis.ui/events app {:after cursor})\",\"ui.state\":\"(vis.ui/state app)\",\"attachment\":\"(vis/attachment target)\",\"gather\":\"(vis/gather #(f) #(g))\",\"attach\":\"(vis/attach source {:filename name})\",\"show\":\"(vis/show path {:start 40 :limit 20})\",\"edit\":\"(vis/edit path old new)\",\"wait\":\"(vis/wait handle 60000)\",\"wait_first\":\"(vis/wait-first handles 60000)\",\"next_page\":\"(vis/next-page page)\",\"logs\":\"(vis/logs handle {:lines 50})\",\"read_attachment\":\"(vis/read-attachment target)\",\"ui.patch\":\"(vis.ui/patch app patch)\",\"ui.close\":\"(vis.ui/close app ending)\",\"contract\":\"(vis/contract 'vis/show)\",\"all\":\"(vis/all page 5)\",\"ui.changed\":\"(vis.ui/changed app)\",\"defs\":\"(vis/defs)\",\"apropos\":\"(vis/apropos pattern)\",\"attachments\":\"(vis/attachments)\",\"mcp_prompts\":\"(vis/mcp-prompts server)\",\"doc\":\"(vis/doc 'vis/grep)\",\"result\":\"(vis/result handle 60000)\"},\"overlays\":{\"show\":{\"notes\":\"Use `(vis/next-page page)` to continue or `(vis/all page)` to read the rest.\"},\"edit\":{\"notes\":\"For a batch, give a sequence: `(vis/edit path [[old new] ...])`.\"},\"ls\":{\"notes\":\"Examples: `(vis/ls [dir {:path other :depth 2}])`, `(vis/next-page page)`, `(:next-offset page)`, `(vis/pages page 10)`, `(vis/all page)` and `(vis/all page N)`.\"},\"grep\":{\"call\":\"(vis/grep {:query q :paths [\\\"src\\\"] :context 1})\",\"text\":\"Find a definition, a reference or a file. Search the whole repository or the named files and directories. Use one options map. `:query` takes a string or a vector of strings. The default is literal smart-case search with fuzzy file-name matches. Set `:is_regex true` to search content only with a regular expression. Use `:include` and `:exclude` to filter paths with globs. Set `:context 0` for locations only or `:is_files_only true` for match counts by file. Set `:limit` to cap a page. Only use `:offset` to continue the same query. Set `:is_hidden true` to include hidden paths. Use `:is_ignored true` only for ignored paths you need and restrict `:paths` to the relevant directory.\",\"result\":\"Returns: A page of numbered hits, grouped by file. Print it with `(println page)`. `(vis/next-page page)` gives the next page or nil. `(:next-offset page)` gives its offset. Use `(vis/pages page 5)` to read at most five pages.\",\"result_tail\":\"Use `(vis/all page 5)` to read one text window of at most five pages.\"},\"bash\":{\"call\":\"(vis/bash command {:cwd dir})\",\"text\":\"Start a command and return a handle at once. Use Clojure for file and data work. Use `(vis/wait sh 60000)` to wait without stopping a running command. Use `(vis/result sh 60000)` for its final result, `(vis/snapshot sh)` for its current state, or `(vis/logs sh {:lines 50})` for the last 50 log lines. To give input, use `(vis/send sh {:text \\\"y\\\" :is_enter true})`. Stop it with `(vis/cancel sh)`.\",\"result\":\"Returns: A shell Task handle. Its final result has string keys, including `exit` and `out`.\"},\"fold_session\":{\"call\":\"(vis/fold_session scope gist)\",\"text\":\"Fold completed work into a gist. Copy the last completed scope from a tool result. Preserve the user's requests, facts, paths, decisions and checks in the gist. For example, `(println (vis/fold_session \\\"-t2/i3\\\" gist))` folds through turn 2, step 3.\",\"result\":\"Returns: A receipt with the saved gist or a reason why the scope cannot fold.\"},\"read_session\":{\"call\":\"(vis/read_session id {:search \\\"words\\\"})\",\"text\":\"Find a fact in one session. Pass each known word. Add `:view \\\"blocks\\\"` to search code and output. Use `:turn N` to read one turn. With introspection off, only a child can use this tool, and it must pass its parent ID from `(get-in vis/session [\\\"agent\\\" \\\"parent_id\\\"])`. With introspection on, omit the ID to read the current session.\",\"result\":\"Returns: A map with string keys `session`, `session_id`, `view` and the selected data. Search results include line text and its location. For a block, use `:view \\\"blocks\\\"` with `:turn`, `:iteration` and `:block`. Positions start at 1. `:offset` and `:limit` page search results or text slices. Other `:view` values are \\\"index\\\", \\\"usage\\\", \\\"diagnosis\\\", \\\"council\\\", \\\"events\\\" and \\\"full\\\".\"},\"council.run\":{\"call\":\"(council/run [{:task \\\"Check the affected tests\\\" :role \\\"verify\\\"}])\",\"text\":\"Start tasks in input order. Only a leader can start children. Children share the checkout. Give each child the facts, paths and completion criteria. The `:role` is \\\"research\\\", \\\"implement\\\" or \\\"verify\\\". For an independent check, start a verifier early. Check each reported failure. Fix a failed dependency before you retry blocked work.\\n\\nA task is a string or a map with `:task` and optional `:title`, `:role`, `:model`, `:provider`, `:iteration_budget`, `:files`, `:after` and `:child`. Set `:model` and `:provider` together. In `:after`, use a handle, child ID or session ID. In `:files`, `:write`, `:read_only` and `:deny` are lists of paths or globs.\\n\\nUse `(vis/result child)` for the final record and `(vis/snapshot child)` for the current record. Answer any open request before waiting again. `status` gives the task state; `outcome` gives the verifier's verdict, even when the state is completed. Use `(vis/wait-first (conj children watch))` with a `watch` from `(council/changed)` to wait for an open request or a child. Use `(vis/cancel child)` to stop that attempt.\\n\\nFor follow-up work, use `(council/run [{:child child :task \\\"Fix X\\\"}])`. Add `:files` only to change the grant for this attempt. If the budget ran out, read the answer and use `council/extend` before you start another attempt.\"}}}"))
(defn qualified-name
  "Join the namespace and member of a public name."
  [space member]
  (if (some? space) (str space (get-in descriptor ["naming" "separator"]) member) member))

(defn id-parts
  "Split an ID at its last namespace separator."
  [^String id]
  (let [separator (get-in descriptor ["naming" "id_separator"])
        at (.lastIndexOf id ^String separator)]
    (if (neg? at) [nil id] [(subs id 0 at) (subs id (+ at (count separator)))])))

(defn builtin-name
  "Return the legacy public name for a built-in ID."
  [id]
  (let [{:strs [names default_namespace builtin_namespaces]} (get descriptor "naming")
        [space member] (id-parts id)]
    (or (get names id)
        (qualified-name (get builtin_namespaces space (or space default_namespace)) member))))

(defn- wire-member
  [space binding id]
  (let [{:strs [id_separator qualified_wire_separator wire_namespace_replacements wire_predicate_prefix]}
        (get descriptor "naming")
        wire-space (reduce-kv str/replace space wire_namespace_replacements)
        marker (when (str/ends-with? (name binding) "?") wire_predicate_prefix)]
    (or (some (fn [separator]
                (let [prefix (str marker wire-space separator)]
                  (when (str/starts-with? id prefix)
                    (str marker (subs id (count prefix))))))
              (distinct [qualified_wire_separator id_separator]))
        id)))

(defn extension-name
  "Return the public name from a binding, ID and optional owner binding and alias."
  [binding id owner-binding owner-alias]
  (let [[space member] (id-parts id)]
    (cond (namespace binding) (qualified-name (namespace binding) (wire-member (namespace binding) binding id))
          space (qualified-name space member)
          owner-alias (qualified-name owner-alias (if-let [owner-space (some-> owner-binding namespace)]
                                                    (wire-member owner-space owner-binding id)
                                                    id))
          :else (qualified-name (get-in descriptor ["naming" "default_namespace"]) id))))

(ns session-ui-port
  "Media requests from the local UI builders. Bind the request function for an active block.")

(def ^:dynamic *request-media* nil)

(defn request-media [operation payload]
  (if *request-media*
    (*request-media* operation payload)
    (throw (ex-info "No UI media service is bound." {:code "unavailable"}))))

(ns
 vis.ui
 "Build live app declarations. The engine validates node data."
 (:refer-clojure :exclude [compare])
 (:require [clojure.string :as str]
           [clojure.walk :as walk]))
(def ^:private sdk-data (cheshire.core/parse-string "{\"item_defaults\":{\"lane\":{\"tone\":\"idle\"},\"scene_object\":{\"z\":0,\"scale\":1,\"x\":0,\"ry\":0,\"rz\":0,\"rx\":0,\"y\":0,\"is_emissive\":false,\"color\":\"#cccccc\"},\"step\":{\"tone\":\"idle\"}},\"node_bounds\":{\"badge\":{\"badges\":32},\"board\":{\"columns\":12,\"epics\":100,\"id\":200,\"issues\":1000,\"label\":200,\"people\":100,\"selected_ids\":1},\"button\":{},\"canvas\":{\"cards\":200,\"focus\":200,\"id\":200,\"label\":200,\"selected_ids\":200,\"threads\":100},\"card\":{},\"chart\":{\"categories\":64,\"series\":8},\"checkbox\":{},\"code\":{},\"collapsible\":{},\"compare\":{},\"datetime\":{},\"dialog\":{},\"diff\":{\"children\":24,\"patch\":1000000,\"previews\":200,\"threads\":200},\"divider\":{},\"flex\":{},\"grid\":{},\"heading\":{},\"image\":{\"alt\":300},\"link\":{\"links\":32},\"list\":{\"items\":200},\"log\":{\"line_tones\":100000,\"lines\":100000},\"media\":{\"alt\":300},\"menu\":{\"children\":64},\"multiline\":{},\"otp\":{},\"paragraph\":{},\"password\":{},\"plaintext\":{},\"progress\":{},\"range\":{},\"scene\":{\"meshes\":32,\"objects\":512},\"section\":{},\"select\":{},\"spinner\":{},\"stat\":{\"stats\":32},\"status\":{},\"steps\":{\"steps\":200},\"table\":{\"groups\":200,\"rows\":5000},\"tally\":{},\"thread\":{\"draft\":20000,\"messages\":200},\"timeline\":{\"lanes\":100},\"toggle\":{\"options\":8}},\"source_rules\":{\"picture\":{\"probe_bytes\":64},\"media\":{\"url_pattern\":\"^https?://\"}},\"source_text\":{\"image\":{\"alt\":[1,300,\"an image needs alt text of 1 to 300 characters\"]},\"media\":{\"alt\":[1,300,\"a media node needs alt text of 1 to 300 characters\"]}},\"arrow_plan\":[[\"\",[\"if\",[\"present\",\"$sources\"],[\"if\",[\"present\",\"$explicit\"],[\"fault\",\"exclusive\",{\"field\":\"$field\",\"argument\":\"$argument\"}],[\"plan\",[\"list\",[\"if\",[\"type\",\"$sources\",\"string\",\"object\"],[\"one\",\"$sources\"],[\"collection\",\"$sources\",\"$argument\"]]],[\"edges\",[\"items\",\"$list\",\"$key\",\"$argument\"]],[\"\",[\"last_by_text_key\",\"$edges\",\"$key\"]]]],\"$explicit\"]]],\"declaration_errors\":{\"live_view\":{\"header\":\"each vis.ui.app header node needs an id\"},\"canvas_card\":{\"collection\":\"{argument} must be a collection\",\"exclusive\":\"use {argument} or {field}, not both\",\"item\":\"{argument}[{index}] must be an item ID or an arrow\"}},\"builders\":[{\"shape\":\"live_view\",\"fixed\":{\"placement\":\"attachment\"},\"name\":\"vis.ui.app\",\"primary\":\"title\",\"template\":\"app-nodes\",\"fields\":[{\"rest\":true,\"field\":\"nodes\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Build a declaration for a live app that stays in the session.\\n\\nAn app accepts form nodes, diffs, and threads. The owner can reopen an app with the same `key`. Give up to 32 values from `vis.ui.app.shortcut` in `shortcuts`. Give up to 8 `header` nodes with IDs. The header shows them in order next to the back and close controls. It shows compact controls: buttons, menus, toggles, statuses, badges, `plaintext` inputs, and selects. Give a header input a placeholder. Use a patch to change a header node by ID.\\n\\n`icon` sets the app icon, such as `review`, `chart`, `music`, or `terminal`. `surfaces` sets where the app shows by default. For example, turn off `inline` and set `session` to `chat`. `inline` shows the app in the opening turn. The `session` setting controls where the session apps button shows the app: `sidebar`, `chat`, or `off`. People can change both settings. `settings_name` names the settings and defaults to `key`. Give apps with different keys the same `settings_name` to let them share the settings.\\n\\nA global app has no session. Set `scope` to `global` and give a `key`. People can open it from its icon in the Companion header or with `C-x b o` in the TUI. A program attaches the app; an extension opens its global app. By default, a global app comes back after a gateway restart. Set `is_persistent` to false to let it end at a restart.\"},{\"shape\":\"shortcut\",\"checks\":[\"shortcut\"],\"name\":\"vis.ui.app.shortcut\",\"primary\":\"key\",\"fields\":[{\"arg\":\"target\",\"field\":\"action\",\"coerce\":\"shortcut-target\"}],\"options\":true,\"doc\":\"One app shortcut: `key` sends `action` to the owner, or presses `node_id`.\\n\\n`key` is one printable ASCII character from `!` to `~` (case-sensitive) or\\none named key, such as `Enter` or `ArrowUp`. Give exactly one of `action`\\n(the id of a `shortcut` event) and `node_id` (a button or selectable card).\\n`label` is the short legend text.\"},{\"name\":\"vis.ui.badge\",\"type\":\"badge\",\"fields\":[{\"field\":\"badges\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Build a row of short labels. Each badge has an `id` and `label`, and can have a `tone`. Use badges to show the state or kind of an item, such as `Stable`, `Beta`, or `3 open`.\"},{\"name\":\"vis.ui.board\",\"option_coercions\":{\"people\":\"vector\",\"epics\":\"vector\",\"issues\":\"vector\"},\"type\":\"board\",\"fields\":[{\"field\":\"columns\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"issues\":[]},\"doc\":\"Build a board with columns of issues that people can move, open, and change.\\n\\nBuild `columns` with `vis.ui.board.column`, `issues` with `vis.ui.board.issue`, `people` with `vis.ui.board.person`, and `epics` with `vis.ui.board.epic`. If `is_editable` is true, people can move, create, change, and delete issues. If `is_selectable` is true, a person can select one issue. Set `group_by` to `assignee`, `epic`, or `priority` to put the issues in rows. The board shows all the issues it gets. Filter them in the app.\"},{\"shape\":\"board_column\",\"name\":\"vis.ui.board.column\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build one column of a board. `limit` marks a column that holds too many issues. If `is_done` is true, the issues in the column are marked as done.\"},{\"shape\":\"board_epic\",\"name\":\"vis.ui.board.epic\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"One epic that an issue can name as its `epic`. `color` is #rrggbb.\"},{\"shape\":\"board_issue\",\"name\":\"vis.ui.board.issue\",\"option_coercions\":{\"labels\":\"strings\"},\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"},{\"field\":\"column\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"One issue in `column`.\\n\\nOptional fields: `key` (for example VIS-12), `rank`, `kind` (task, story, bug,\\nepic or subtask), `priority` (highest to lowest), `assignee`, `epic`,\\n`points`, `labels`, `text` (Markdown), `due` (YYYY-MM-DD), `is_flagged`,\\n`subtasks_done`, `subtasks_total` and `updated_at`.\"},{\"shape\":\"board_person\",\"name\":\"vis.ui.board.person\",\"fields\":[{\"arg\":\"label\",\"field\":\"name\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"One person that an issue can name as its `assignee`. `color` is #rrggbb.\"},{\"checks\":[\"command-icon\",\"button-variant\"],\"name\":\"vis.ui.button\",\"type\":\"button\",\"fields\":[{\"field\":\"label\",\"coerce\":\"string\"}],\"options\":true,\"defaults\":{\"is_disabled\":false},\"doc\":\"Build a button for an operator action. Accepted presses increment `clicks` in the view state.\\n\\n`variant` is `primary`, `secondary` (the default), or `destructive`. Give one primary action per form. No callback or code crosses the wire. Disabled buttons and completed receipts cannot be activated. `reveals` names an app key of the same owner. A press also shows that app.\"},{\"name\":\"vis.ui.canvas\",\"type\":\"canvas\",\"fields\":[{\"field\":\"cards\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"cards\":[]},\"doc\":\"A board of items with arrows that a person can pan and zoom.\\n\\nBuild items with `ui.canvas.card` or a builder for another item kind.\\nAn item usually goes one step after the last item that it comes from.\\n`flow` sets the direction of the steps. With `auto`, a wide window puts\\nthe steps from left to right. A narrow window puts them from top to bottom.\\n`pattern` sets the background. `zoom` sets the scale. At 1 the items are\\nfull size. At 0 the board fits the focus. `focus` names the item in the center.\\nOther options are `is_locked`, `is_selectable`, `selected_ids`, and `label`.\\nPass opening threads with `threads`. Each has an ID, `item_id`, and messages.\"},{\"shape\":\"canvas_card\",\"name\":\"vis.ui.canvas.card\",\"template\":\"item-edges\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build an item with a title and optional text, style, and arrows.\\n\\nPass an item ID or a `vis.ui.canvas.edge` value to `after`, or pass a list of\\nthem. Each arrow ends at this item. `column` sets the step and `row` sets\\nthe place in that step. `parent` names the frame that holds this item.\\n`kind` sets the item kind. The default is `card`.\\nUse `color`, `fill`, `border`, `size`, and `icon` to set the style.\\nBuild `picture` with `vis.ui.canvas.picture`. For `media`, give an object\\nwith `kind`, `url`, and `alt`.\"},{\"shape\":\"canvas_edge\",\"checks\":[\"canvas-edge\"],\"name\":\"vis.ui.canvas.edge\",\"primary\":\"from\",\"primary_arg\":\"source\",\"fields\":[],\"options\":true,\"doc\":\"Build an arrow from `source_id` to the item that holds it.\\n\\nPass the arrow to the item's `after`. Set its appearance with `label`, `tone`, `color`, `route`, `line`, `start_mark`, and `end_mark`. Set `is_active` to true to animate the arrow. `animation` sets the type of movement.\"},{\"shape\":\"canvas_card\",\"fixed\":{\"kind\":\"frame\"},\"name\":\"vis.ui.canvas.frame\",\"delegate\":\"vis.ui.canvas.card\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build a frame. Its items use this ID as their `parent`.\"},{\"shape\":\"canvas_card\",\"fixed\":{\"kind\":\"note\"},\"name\":\"vis.ui.canvas.note\",\"delegate\":\"vis.ui.canvas.card\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build a note. Set its content with `text`.\"},{\"shape\":\"canvas_picture_declaration\",\"name\":\"vis.ui.canvas.picture\",\"primary\":\"source\",\"template\":\"canvas-picture\",\"fields\":[{\"field\":\"alt\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"Build an item picture from bytes or a file path.\\n\\n`alt` says what the picture shows. The media type and size come from the\\npicture. A given `media_type` must match. Setting `fit` to `contain` keeps the whole\\npicture visible. The default, `cover`, fills the area and can cut the edges.\"},{\"shape\":\"canvas_card\",\"fixed\":{\"kind\":\"shape\"},\"name\":\"vis.ui.canvas.shape\",\"delegate\":\"vis.ui.canvas.card\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build a shape. `shape` sets the outline. The default is `rectangle`.\"},{\"shape\":\"canvas_card\",\"fixed\":{\"kind\":\"text\"},\"name\":\"vis.ui.canvas.text\",\"delegate\":\"vis.ui.canvas.card\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build a text label. Add a second line with `text`.\"},{\"name\":\"vis.ui.card\",\"type\":\"card\",\"fields\":[{\"field\":\"title\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build a titled card with optional `text`, `tone`, and one `meta` line. If `is_selectable` is true, the person can activate the card like a button. The live node tracks the number of activations in `clicks`. `reveals` names an app key of the same owner. Activation also shows that app.\"},{\"name\":\"vis.ui.chart\",\"type\":\"chart\",\"fields\":[{\"field\":\"series\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Show numbers as bars or lines. `kind` is `bar` (the default) or `line`. Each series has an `id`, a `label`, and `values`, with an optional `tone`. `values` contains the numbers to show. `categories` names the values of every series in order, such as the days of a week. A terminal shows the same numbers with block characters.\"},{\"name\":\"vis.ui.checkbox\",\"type\":\"checkbox\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Return a checkbox field. The answer is true or false.\\n\\nIn Vis, if `is_required` is true, the box must be ticked.\"},{\"name\":\"vis.ui.code\",\"type\":\"code\",\"fields\":[{\"field\":\"text\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Literal code. Whitespace is kept, and content is never executed.\\n\\n`start_line` numbers each line from that line number. `marks` holds the line\\nnumbers to mark, such as the line where a check failed.\"},{\"checks\":[\"command-icon\"],\"name\":\"vis.ui.collapsible\",\"type\":\"collapsible\",\"fields\":[{\"arg\":\"label\",\"field\":\"label\",\"coerce\":\"string\"},{\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"default_expanded\":false},\"doc\":\"A part of the view that a person opens and closes with its label.\\n\\nLocal choices stay through updates. Receipts start closed.\"},{\"name\":\"vis.ui.compare\",\"type\":\"compare\",\"fields\":[{\"field\":\"rows\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Return labelled values one under the other, such as expected and actual values.\\n\\nGive each row a `label` and a `text`, and optionally a `tone` and a `language`.\"},{\"name\":\"vis.ui.datetime\",\"type\":\"datetime\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Return a date, time or date-and-time field. The answer is text or null.\\n\\nThe text has no time zone. Its form is `YYYY-MM-DD` for `mode` `date`, `HH:MM` for\\n`time` and `YYYY-MM-DDTHH:MM` for `datetime`, the default. `min`, `max` and\\n`default` use the same form.\"},{\"name\":\"vis.ui.dialog\",\"type\":\"dialog\",\"fields\":[{\"arg\":\"title\",\"field\":\"label\",\"coerce\":\"string\"},{\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"is_open\":false},\"doc\":\"Build a dialog with a `title`. While the dialog is open, it shows its children over the view. Change `is_open` to open or close it. When a person closes it, the host sets `is_open` to false and sends an `activate` event for the node ID. A submit button collects the inputs of the dialog.\"},{\"name\":\"vis.ui.diff\",\"type\":\"diff\",\"fields\":[{\"field\":\"patch\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"A unified diff that people review line by line in an app.\\n\\nPeople comment on a line and send their comments. The owner answers in the same\\nthread. `old_revision` and `new_revision` name the compared versions.\\n`children` is the toolbar of the diff. Give it buttons for actions, menus\\nfor commands and toggles for choices.\\n`previews` holds a `vis.ui.diff.preview` for each changed picture, sound or\\nvideo. A surface shows each one under the header of its file.\"},{\"shape\":\"diff_preview\",\"name\":\"vis.ui.diff.preview\",\"primary\":\"path\",\"fields\":[{\"field\":\"node\",\"coerce\":\"as-given\"}],\"options\":false,\"doc\":\"Build a picture, sound, or video preview for the changed file at `path`. Build `node` with `vis.ui.image` or `vis.ui.media`. Use `before` to include the old version.\"},{\"name\":\"vis.ui.divider\",\"type\":\"divider\",\"fields\":[],\"options\":true,\"doc\":\"A horizontal rule. In a menu, it separates commands.\"},{\"checks\":[\"flex-direction\"],\"name\":\"vis.ui.flex\",\"type\":\"flex\",\"fields\":[{\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"direction\":\"column\"},\"doc\":\"Lay out children in a row or a column. A leading string names this layout.\\n\\n`align` sets the cross axis. In a row, `justify` sets the main axis, and `is_wrapping` starts a new line when the children do not fit. If `is_growing` is true on a child, that child takes free space along the main axis.\"},{\"name\":\"vis.ui.grid\",\"type\":\"grid\",\"fields\":[{\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Lay out children in equal columns. A leading string names this layout.\\n\\n`columns` caps the number of columns, and `min_width` sets the smallest\\nwidth of each column. A narrow surface shows fewer columns.\"},{\"name\":\"vis.ui.heading\",\"type\":\"heading\",\"fields\":[{\"field\":\"text\",\"coerce\":\"string\"}],\"options\":true,\"defaults\":{\"level\":2},\"doc\":\"Build a heading for a form or a live view. A live heading has an `id` and `text`. The heading `level` ranges from 1 to 6.\"},{\"name\":\"vis.ui.image\",\"type\":\"image\",\"template\":\"image-source\",\"fields\":[{\"field\":\"source\",\"coerce\":\"as-given\"},{\"field\":\"alt\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"Build a picture in an app from bytes or a file path. `alt` says what it shows for a person who cannot see it. Set `before` to bytes, a file path, or a declaration from `vis.ui.picture` to compare the old picture with the new one. The media type comes from the magic bytes. The width and height come from the header. Vis refuses pictures larger than the contract permits.\"},{\"name\":\"vis.ui.link\",\"type\":\"link\",\"fields\":[{\"field\":\"links\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Return a link node. Each link has an `id`, a `label` and a `target`.\\n\\nUse `target_kind` to mark a path or an attachment.\"},{\"name\":\"vis.ui.listing\",\"type\":\"list\",\"fields\":[{\"field\":\"items\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"is_ordered\":false},\"doc\":\"Build a list. Each item has an `id` and `text`, and can have a `detail` and `tone`. If `is_ordered` is true, the list shows item numbers. The wire type is `list`.\"},{\"name\":\"vis.ui.media\",\"type\":\"media\",\"template\":\"media-source\",\"fields\":[{\"field\":\"source\",\"coerce\":\"as-given\"},{\"field\":\"alt\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"A sound or a video in an app, from bytes, a file path or a web address.\\n\\n`alt` says what it holds, for a person who cannot play it. The media type of\\nbytes comes from their magic bytes. `kind` is \\\"audio\\\" or \\\"video\\\"; bytes that\\nmore than one kind can hold, such as MP4, and a web address need it. With\\n`before` (bytes, a path or a web address), the surface also plays the old\\nversion. Media larger than the contract allows is refused.\"},{\"checks\":[\"command-icon\"],\"name\":\"vis.ui.menu\",\"type\":\"menu\",\"fields\":[{\"arg\":\"label\",\"field\":\"label\",\"coerce\":\"string\"},{\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Open a list of buttons, submenus and dividers.\\n\\nA button sends its own `activate` event. `is_selected` marks a current\\nchoice. With an icon, the label is only the accessible name.\"},{\"name\":\"vis.ui.multiline\",\"type\":\"multiline\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Return a multiline text field. A text answer keeps its newlines.\\n\\nAn optional field without a value can give null.\"},{\"name\":\"vis.ui.otp\",\"type\":\"otp\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Build a one-time code field. In Vis, a nonblank answer is a `vis-secret:` handle.\\n\\n`min_length` and `max_length` set the permitted number of digits: 6 by default,\\n12 at most. The code has only digits; Vis removes spaces and hyphens from the\\ninput. An optional code can give null.\"},{\"name\":\"vis.ui.output\",\"type\":\"log\",\"fields\":[],\"options\":true,\"doc\":\"Build durable output that can open and close independently. It starts closed by default. Set `default_expanded` to true to open the active log at first. Updates keep the local choice. A completed receipt starts closed. Hiding the log does not clear its lines. `window_lines` limits only the active window, not the durable record.\\n\\nSet `tone` (for example `warn`) to style complete lines. Lines with no tone stay plain. Initial `line_tones` match `lines` one for one. Redact text before you write it. Vis shows ANSI controls as text and does not execute them.\"},{\"name\":\"vis.ui.paragraph\",\"type\":\"paragraph\",\"fields\":[{\"field\":\"text\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Build Markdown prose for a form or a live view. A live paragraph has an `id` and `text` and supports inline Markdown.\"},{\"name\":\"vis.ui.password\",\"type\":\"password\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Return a masked password field. A nonblank answer is a `vis-secret:` handle.\\n\\n`reveal` the handle on the trusted side, and never log it. An optional field\\nwithout a value can give null.\"},{\"shape\":\"picture\",\"name\":\"vis.ui.picture\",\"primary\":\"source\",\"template\":\"picture-source\",\"fields\":[],\"options\":true,\"doc\":\"Build a picture declaration from bytes or a file path for `before` in `vis.ui.image`. The media type comes from the magic bytes. A given `media_type` must match. Width and height come from the header. Vis and this builder refuse pictures that exceed the byte or pixel limit, have a different type, or do not give their size in the header.\"},{\"shape\":\"picture\",\"name\":\"vis.ui.picture.type\",\"primary\":\"data\",\"template\":\"picture-probe\",\"fields\":[],\"options\":false,\"doc\":\"Read the media type of picture bytes from the magic bytes of the contract. The result is null if no type matches.\"},{\"checks\":[\"command-icon\"],\"name\":\"vis.ui.plaintext\",\"type\":\"plaintext\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Return a single-line text field. The answer is text or null.\"},{\"name\":\"vis.ui.progress\",\"type\":\"progress\",\"fields\":[],\"options\":true,\"doc\":\"Build a progress bar. Give `value` from 0 to 1, or `done` and `total`.\\n\\nWithout them, the bar is indeterminate.\"},{\"name\":\"vis.ui.scene\",\"option_coercions\":{\"objects\":\"vector-or-empty\",\"meshes\":\"vector-or-empty\"},\"type\":\"scene\",\"fields\":[{\"field\":\"width\",\"coerce\":\"as-given\"},{\"field\":\"height\",\"coerce\":\"as-given\"}],\"options\":true,\"defaults\":{\"objects\":[],\"meshes\":[]},\"doc\":\"A 3D world in an app. Send shapes, places and colours, never code.\\n\\nAxes: x right, y up, z toward the viewer. The camera fits the rectangle from\\nthe origin to the `width` and `height` at Z = 0. `fov` is the vertical field of view in\\ndegrees; 0 draws orthographic. Surfaces ease objects between ticks of\\n`tick_ms`. With `is_wrapping`, an object that crosses an edge eases across\\nit. Build items with `vis.ui.scene.object` and `vis.ui.scene.mesh`. Options:\\n`background`, `fov`, `is_wrapping`, `tick_ms`, `label`.\"},{\"shape\":\"scene_mesh\",\"name\":\"vis.ui.scene.mesh\",\"fields\":[{\"field\":\"vertices\",\"coerce\":\"float-vectors\"},{\"field\":\"faces\",\"coerce\":\"int-vectors\"}],\"options\":false,\"doc\":\"Build a custom scene mesh. Each vertex has three coordinates in X, Y, Z order. Each face is a triangle of three vertex indices. List the vertices of each face counterclockwise, seen from outside.\"},{\"shape\":\"scene_object\",\"name\":\"vis.ui.scene.object\",\"fields\":[{\"field\":\"mesh\",\"coerce\":\"string\"}],\"options\":true,\"doc\":\"Place and color an object that uses a named built-in or custom mesh. Use `x`, `y`, `z`, `rx`, `ry`, `rz`, `scale`, `color`, and `is_emissive`. Rotations are in degrees and apply in X, Y, Z order. Give a `color` in `#rrggbb` form. An emissive object lights itself instead of using the scene light. Built-in meshes include box, tetrahedron, octahedron, icosahedron, sphere, and cone (apex at positive Y).\"},{\"checks\":[\"command-icon\"],\"name\":\"vis.ui.section\",\"type\":\"section\",\"fields\":[{\"arg\":\"title\",\"field\":\"label\",\"coerce\":\"string\"},{\"rest\":true,\"field\":\"children\",\"coerce\":\"vector\"}],\"options\":false,\"doc\":\"Frame children with an optional label, description and icon.\\n\\nA leading string names this section.\"},{\"name\":\"vis.ui.select\",\"type\":\"select\",\"fields\":[{\"arg\":\"choices\",\"field\":\"options\",\"coerce\":\"vector\"}],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Build a select field for one or more option values. The answer is one option value or null. If `is_multiple` is true, the answer is a list in option order.\"},{\"primary_coerce\":\"as-given\",\"shape\":\"option\",\"name\":\"vis.ui.select.option\",\"primary\":\"value\",\"fields\":[{\"optional\":true,\"field\":\"label\",\"coerce\":\"as-given\"}],\"options\":false,\"doc\":\"Return one option of a select: the `value` of the answer and the `label` that shows.\\n\\nWithout a label, the value shows.\"},{\"name\":\"vis.ui.slider\",\"type\":\"range\",\"fields\":[],\"options\":true,\"copy_id\":[\"name\"],\"doc\":\"Build a slider field with a numeric answer. Set `min`, `max`, and `step` to change the defaults of 0, 100, and 1. The wire type is `range`. Outside Vis the answer can be null.\"},{\"name\":\"vis.ui.spinner\",\"type\":\"spinner\",\"fields\":[],\"options\":true,\"defaults\":{\"is_active\":true,\"text\":\"Working\",\"variant\":\"braille\"},\"doc\":\"A braille, dots, line or pulse indicator. Receipts never animate.\"},{\"name\":\"vis.ui.stat\",\"type\":\"stat\",\"fields\":[{\"field\":\"stats\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Return a node that shows counters. Give each counter an `id`, a `label` and a `value_text`.\"},{\"name\":\"vis.ui.status\",\"type\":\"status\",\"fields\":[{\"field\":\"text\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"Return a status node: one line that tells what happens now.\\n\\nOptions: `text`, `tone`, `detail` and `label`.\"},{\"name\":\"vis.ui.steps\",\"type\":\"steps\",\"fields\":[{\"field\":\"steps\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Return a node that shows steps and their status. Give each step an `id` and a `label`.\\n\\nThe default tone is \\\"idle\\\".\"},{\"checks\":[\"table-columns\"],\"name\":\"vis.ui.table\",\"type\":\"table\",\"fields\":[{\"field\":\"columns\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Build a table. Rows have IDs and cells follow the column order. `order` is `insertion` (the default), `newest-first`, or an object such as `{\\\"by\\\": \\\"column_id\\\", \\\"dir\\\": \\\"desc\\\"}`. Set `is_selectable` to true to let a person select rows. `selected_ids` is shared state. `groups` declares the groups for rows. See `vis.ui.table.group`.\"},{\"shape\":\"table_column\",\"name\":\"vis.ui.table.column\",\"fields\":[{\"field\":\"label\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"Return a table column. Give a nonblank `label` to use it in a table. Alignment is optional.\"},{\"shape\":\"table_group\",\"name\":\"vis.ui.table.group\",\"fields\":[{\"field\":\"label\",\"coerce\":\"as-given\"}],\"options\":true,\"doc\":\"Return a table group. Set the `parent` of a row to the group id to put the row in it.\\n\\n`label` shows instead of the id, and `tone`, `order` and `is_open` are optional.\\nRows stay in the group when its label changes, because they use the group id.\"},{\"shape\":\"row\",\"name\":\"vis.ui.table.row\",\"fields\":[{\"field\":\"cells\",\"coerce\":\"cells\"}],\"options\":true,\"doc\":\"Return one row of a table: the id that later updates use, and its cells.\"},{\"name\":\"vis.ui.tally\",\"type\":\"tally\",\"fields\":[{\"field\":\"segments\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Return counts as one bar of coloured shares, with each count under it.\\n\\nGive each segment a `label`, a `count` and a `tone`, for example\\n`{\\\"label\\\": \\\"passed\\\", \\\"count\\\": 41, \\\"tone\\\": \\\"ok\\\"}`. Options: `total`, the count of\\nall items, while the work runs, and `label`.\"},{\"name\":\"vis.ui.thread\",\"type\":\"thread\",\"fields\":[{\"field\":\"messages\",\"coerce\":\"vector\"}],\"options\":true,\"defaults\":{\"messages\":[]},\"doc\":\"One conversation in an app: people write and send, the owner replies.\"},{\"name\":\"vis.ui.timeline\",\"type\":\"timeline\",\"fields\":[{\"item_defaults\":\"lane\",\"field\":\"lanes\",\"coerce\":\"vector\"}],\"options\":true,\"doc\":\"Show parallel work as bars on one time scale, like a Gantt chart. Each lane has an `id`, `label`, `tone`, and `start`. `detail` and `end` are optional. Times are integer epoch milliseconds. A lane without `end` still runs, and surfaces draw it up to the current time. Lane IDs are unique. A lane must not end before it starts.\"},{\"checks\":[\"option-icons\"],\"name\":\"vis.ui.toggle\",\"type\":\"toggle\",\"fields\":[{\"arg\":\"choices\",\"field\":\"options\",\"coerce\":\"toggle-options\"}],\"options\":true,\"copy_id\":[\"name\"],\"defaults\":{\"is_multiple\":false},\"doc\":\"Choose one option, or a list of options when `is_multiple` is true.\"},{\"primary_coerce\":\"as-given\",\"shape\":\"option\",\"checks\":[\"command-icon\"],\"name\":\"vis.ui.toggle.option\",\"primary\":\"value\",\"fields\":[{\"optional\":true,\"field\":\"label\",\"coerce\":\"as-given\"}],\"options\":true,\"defaults\":{\"label\":\"$primary\"},\"doc\":\"An option with a value and label. An icon replaces the visible label.\"}]}"))
(defn- run-source-plan
  [plan inputs operations]
  (letfn [(value [fields term]
              (cond
                (and (string? term) (str/starts-with? term "$")) (get fields (subs term 1))
                (map? term) (into {} (keep (fn [[key expression]]
                                             (when-some [field (value fields expression)]
                                               [key field]))) term)
                (vector? term)
                (let [[op & args] term]
                  (case op
                    "if" (let [[condition yes no] args]
                           (value fields (if (value fields condition) yes no)))
                    "plan" (run fields args)
                    "present" (some? (value fields (first args)))
                    (apply (get operations op) (map #(value fields %) args))))
                :else term))
            (run [fields rows]
              (loop [fields fields rows (seq rows) result nil]
                (if-let [[key expression] (first rows)]
                  (let [result (value fields expression)]
                    (recur (if (empty? key) fields (assoc fields key result)) (next rows) result))
                  result)))]
    (run inputs plan)))
;; The runtime supplies these fields from the pinned view schema.
(def ^:private item-defaults (get sdk-data "item_defaults"))
(def ^:private node-bounds (get sdk-data "node_bounds"))
(def ^:private source-rules (get sdk-data "source_rules"))
(def ^:private source-text (get sdk-data "source_text"))
(def ^:private arrow-plan (get sdk-data "arrow_plan"))
(def ^:private declaration-errors (get sdk-data "declaration_errors"))

(defn- field-key [field] (keyword (str/replace (name field) "_" "-")))
(defn- without-nils [m] (into {} (remove (comp nil? val)) m))
(defn-
 coerce-field
 [mode value]
 (case
  mode
  "string"
  (str value)
  "vector"
  (some-> value vec)
  "vector-or-empty"
  (vec value)
  "cells"
  (mapv str value)
  "strings"
  (mapv str value)
  "float-vectors"
  (mapv #(mapv double %) value)
  "int-vectors"
  (mapv #(mapv long %) value)
  "toggle-options"
  (mapv #(if (string? %) {:label % :value %} %) value)
  "as-given"
  value))
(defn-
 add-field
 [opts field mode value item-defaults]
 (if
  (= mode "shortcut-target")
  (if (map? value) (merge opts (update-keys value field-key)) (assoc opts field value))
  (let
   [value (coerce-field mode value)]
   (assoc
    opts
    field
    (if
     (and (seq item-defaults) value)
     (mapv #(merge item-defaults (update-keys % field-key)) value)
     value)))))
(defn-
 build-fields
 [type primary copy-id defaults opts fields fixed option-coercions]
 (let
  [opts (update-keys opts field-key) primary-value (second (first primary)) defaults
   (reduce-kv (fn [m k v] (assoc m k (if (= v "$primary") primary-value v))) {} defaults) opts
   (reduce-kv
    (fn [m field mode]
      (let [v (get m field)]
        (if (or (some? v) (= mode "vector-or-empty"))
          (assoc m field (coerce-field mode v))
          m)))
    (merge defaults opts)
    option-coercions) opts
   (reduce
    (fn
     [m [field mode value item-defaults]]
     (if
      (and (nil? value) (contains? defaults field))
      m
      (add-field m field mode value item-defaults)))
    opts
    fields) result (merge opts (into {} primary) (zipmap copy-id (repeat primary-value)) fixed)
   result (if (seq copy-id) (dissoc result :id) result)]
  (cond-> (if (seq copy-id) result (without-nils result)) type (assoc :type type))))
(defn
 node
 "Build any node from its contract type, id and options."
 ([type id] (node type id {}))
 ([type id opts] (assoc opts :type (name type) :id (str id))))
(defn- media-source [source]
  (if (string? source) {"path" source} {"data" source}))
(defn-
 media-fields
 [rule source kind media-type]
 (let
  [request
   (if
    (and (string? source) (some-> (get-in source-rules [rule "url_pattern"]) re-pattern (re-find source)))
    {"url" source}
    (media-source source))]
  (update-keys
   (session-ui-port/request-media
    rule
    (cond-> request kind (assoc "kind" (name kind)) media-type (assoc "media_type" media-type)))
   field-key)))
(defn-
 check-alt!
 [alt component field]
 (let [[minimum maximum message] (get-in source-text [component field])]
   (when-not (and (string? alt) (not (str/blank? alt))
                  (<= minimum (count (re-seq #"(?s)." alt)) maximum))
     (throw (ex-info message {})))))
(defn- field-fault [shape code fields]
  (str/replace (get-in declaration-errors [shape code])
               #"\{([a-z_]+)\}" (fn [[_ key]] (str (get fields key)))))
(defn- last-by-text-key [items key]
  (let [field (keyword key)
        id #(or (get % field) (get % key))]
    (if (every? (comp string? id) items)
      (let [[order found]
            (reduce (fn [[order found] item]
                      (let [id (id item)
                            key (if (str/blank? id) id (str/trim id))]
                        [(cond-> order (not (contains? found key)) (conj key))
                         (assoc found key item)]))
                    [[] {}]
                    items)]
        (mapv found order))
      items)))
(defn- expand-edges [sources explicit]
  (letfn [(fault [code fields]
             (throw (ex-info (field-fault "canvas_card" code fields)
                             {:media-error (if (= "exclusive" code) "ValueError" "TypeError")})))
          (items [values key argument]
            (mapv (fn [index source]
                    (cond (map? source) source
                          (string? source) {(keyword key) source}
                          :else (fault "item" {"argument" argument "index" index})))
                  (range) values))]
    (run-source-plan
      arrow-plan {"sources" sources "explicit" explicit "argument" "after" "field" "edges" "key" "from"}
      {"type" (fn [value & kinds]
                (some #((case % "string" string? "object" map?) value) kinds))
       "one" vector
       "collection" (fn [value argument]
                      (if (coll? value) value (fault "collection" {"argument" argument})))
       "items" items
       "last_by_text_key" last-by-text-key
       "fault" fault})))
(declare picture)
(defn-
 before-picture
 [source]
 (if
  (map? source)
  (update-keys
   (session-ui-port/request-media
    "picture"
    {"picture" (update-keys source #(str/replace (name %) "-" "_"))})
   field-key)
  (picture source)))

(def ^:private templates
  '{"app-nodes"
    [([title & nodes]
      (let
       [[opts nodes]
        (if
         (and (map? (first nodes)) (not (or (:type (first nodes)) (get (first nodes) "type"))))
         [(first nodes) (rest nodes)]
         [{} nodes]) {:as opts :keys [header]} (update-keys opts field-key) request
        (assoc (dissoc opts :header) :placement $placement :title (str title) :nodes (vec nodes))
        request
        (reduce
         (fn [m field] (if-some [v (get m field)] (assoc m field (str v)) m))
         request
         [:description :key :settings-name])]
       (if
        (nil? header)
        request
        (let
         [header
          (mapv
           (fn
            [node]
            (let
             [id (or (:id node) (get node "id") (:name node) (get node "name"))]
             (when-not
              (and (map? node) id (not= "" id))
              (throw (ex-info (get-in declaration-errors ["live_view" "header"]) {})))
             (assoc (update-keys node field-key) :id (str id))))
           header)]
         (assoc request :nodes (into header nodes) :header (mapv :id header))))))]
    "image-source"
    [([id source alt] (image id source alt {}))
     ([id source alt opts]
      (check-alt! alt "image" "alt")
      (let
       [{:as opts :keys [before media-type]} (update-keys opts field-key)]
       (node
        :image
        id
        (cond->
         (merge
          (without-nils (dissoc opts :before :media-type))
          (picture source {:media-type media-type})
          {:alt alt})
         (some? before)
         (assoc :before (before-picture before))))))]
    "media-source"
    [([id source alt] (media id source alt {}))
     ([id source alt opts]
      (check-alt! alt "media" "alt")
      (let
       [{:as opts :keys [before kind media-type]} (update-keys opts field-key) fields
        (media-fields "media" source kind media-type)]
       (node
        :media
        id
        (cond->
         (merge (without-nils (dissoc opts :before :kind :media-type)) fields {:alt alt})
         (some? before)
         (assoc :before (dissoc (media-fields "media" before (:kind fields) nil) :kind))))))]
    "picture-source"
    [([source] (picture source {}))
     ([source opts] (media-fields "picture" source nil (:media-type (update-keys opts field-key))))]
    "canvas-picture"
    [([source alt] (picture source alt {}))
     ([source alt opts]
      (let
       [opts (update-keys opts @#'vis.ui/field-key) canvas
        (cond-> {"alt" alt} (some? (:fit opts)) (assoc "fit" (:fit opts))) request
        (cond->
         (assoc (@#'vis.ui/media-source source) "canvas" canvas)
         (some? (:media-type opts))
         (assoc "media_type" (:media-type opts)))]
       (update-keys (session-ui-port/request-media "picture" request) @#'vis.ui/field-key)))]
    "picture-probe"
    [([data]
      (let
       [limit (get-in @#'vis.ui/source-rules ["picture" "probe_bytes"])
        bytes
        (cond
         (bytes? data)
         (byte-array (take limit data))
         (sequential? data)
         (byte-array (map unchecked-byte (take limit data)))
         :else
         data)]
       (get
        (session-ui-port/request-media "picture" (assoc (@#'vis.ui/media-source bytes) "type_only" true))
        "media_type")))]
    "item-edges"
    [([id title] (card id title {}))
     ([id title opts]
      (let [{:as opts :keys [after edges]} (update-keys opts @#'vis.ui/field-key)
            result (@#'vis.ui/expand-edges after edges)
            opts (cond-> (dissoc opts :after)
                   (some? after) (assoc :edges (when (seq result) result)))]
        (into {:id (str id) :title (str title)} (remove (comp nil? val)) opts)))]})

(defn- field-keys [m] (update-keys (or m {}) field-key))

(defn- field-arg [field] (symbol (name (field-key (get field "arg" (get field "field"))))))

(defn- builder-arity
  [{:strs [type primary copy_id defaults fixed delegate option_coercions] :as row} fields options?]
  (let [primary
        (or primary "id")

        primary-arg
        (symbol (get row "primary_arg" primary))

        primary-value
        (if (= "as-given" (get row "primary_coerce")) primary-arg (list 'str primary-arg))

        arglist
        (into [primary-arg]
              (mapcat #(cond-> [] (get % "rest") (conj '&) true (conj (field-arg %))))
              fields)

        arglist
        (cond-> arglist
          options?
          (conj 'opts))

        opts
        (if options? 'opts {})

        fixed
        (field-keys fixed)]

    (list arglist
          (if delegate
            (let [[_ ns part] (re-matches #"(.+)\.([^.]+)" delegate)]
              (list* (symbol ns part)
                     primary-arg
                     (concat (map field-arg fields) [(list 'merge opts fixed)])))
            (list '(var vis.ui/build-fields)
                  type
                  [[(field-key primary) primary-value]]
                  (mapv field-key copy_id)
                  (field-keys defaults)
                  opts
                  (mapv (fn [{:strs [field coerce item_defaults] :as descriptor}]
                          [(field-key field) coerce (field-arg descriptor)
                           (when item_defaults (field-keys (get item-defaults item_defaults)))])
                        fields)
                  fixed
                  (field-keys option_coercions))))))

(defn- local-arities
  [{:strs [fields options] :as row}]
  (let [possible-fields (if (get (peek fields) "optional") [(pop fields) fields] [fields])]
    (concat (map #(builder-arity row % false) possible-fields)
            (when options [(builder-arity row fields true)]))))

(defn- builder-form
  [{:strs [name doc template] :as row}]
  (let [var-name (symbol (last (str/split name #"\.")))
        arities (if template
                  (let [forms (or (get templates template)
                                  (throw (ex-info "Unknown builder template." {:name name :template template})))]
                    (walk/postwalk-replace {'$placement (get-in row ["fixed" "placement"])} forms))
                  (local-arities row))]
    (list* 'defn var-name doc arities)))

(defn- builder-ns [{:strs [name]}] (subs name 0 (str/last-index-of name ".")))

(defn- builder-order
  [{:strs [name delegate]}]
  ;; Source helpers must be defined before a builder that calls them.
  [(cond (#{"vis.ui.picture" "vis.ui.canvas.edge"} name) 0
         delegate 2
         :else 1) name])

(let [groups (group-by builder-ns (get sdk-data "builders"))
      install (fn [builders] (run! #(eval (builder-form %)) (sort-by builder-order builders)))]
  (install (get groups "vis.ui"))
  (doseq [[target builders] (sort-by key (dissoc groups "vis.ui"))]
    (eval (if (= target "vis.ui.picture")
            '(ns vis.ui.picture (:refer-clojure :exclude [type]))
            (list 'ns (symbol target))))
    (install builders)))

(ns vis.ui.limit)

(defn
 bound
 "Read the bound on item count or text length for a field."
 [node-type field]
 (let
  [type (name node-type) field (clojure.string/replace (name field) "-" "_")]
  (when-not
   (contains? @#'vis.ui/node-bounds type)
   (throw (ex-info (str "unknown node type '" type "'") {})))
  (or
   (get-in @#'vis.ui/node-bounds [type field])
   (throw (ex-info (str "a " type " node has no bound on '" field "'") {})))))
(defn
 fit
 "Return [kept left] for the named field."
 [items node-type field]
 (let
  [items (vec items) kept (min (count items) (bound node-type field))]
  [(subvec items 0 kept) (- (count items) kept)]))
