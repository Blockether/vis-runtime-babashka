(ns session-coordination
  "Project admitted history, fold, Council, and MCP names."
  (:require [clojure.string :as str]
            [session-tasks :as tasks]))

(def ^:private mcp-id "session.mcp_call")

(def ^:private names
  {"session.fold_session" ['vis 'fold_session]
   "read-session" ['vis 'read_session]
   "get-session" ['vis 'get_session]
   "list-sessions" ['vis 'list_sessions]
   "main-agent-instructions" ['vis 'main_agent_instructions]
   "update_goal" ['vis 'update_goal]
   "council.ask_budget" ['council 'ask_budget]
   "council.ask_files" ['council 'ask_files]
   mcp-id ['vis 'mcp-call]})

(defn target [id] (get names id))

(defn help-rows [ids]
  (when (ids mcp-id)
    {'vis/mcp! "List a server's exact tool names and bind its catalog."
     'vis/mcp-prompts "List MCP prompts."
     'vis/mcp-prompt "Read one MCP prompt."}))

(defn members [mcp] (:members @mcp))

(defn- server! [mcp fail! requested]
  (let [requested (str requested)
        servers (:servers @mcp)]
    (or (find servers requested)
        (some (fn [[server row]]
                (when (= requested (get row "python_name")) [server row])) servers)
        (fail! "unavailable" "The MCP server is not available."))))

(defn- arguments [fail! & maps]
  (when-not (every? #(or (nil? %) (map? %)) maps)
    (fail! "invalid_arguments" "Give MCP arguments in maps."))
  ;; MCP keys are input schema names. Do not normalize their spelling.
  (apply merge {} (map #(update-keys % (fn [k] (if (keyword? k) (name k) k))) maps)))

(def ^:private reserved-members
  #{"False" "None" "True" "and" "as" "assert" "async" "await" "break" "class"
    "continue" "def" "del" "elif" "else" "except" "finally" "for" "from" "global"
    "if" "import" "in" "is" "lambda" "nonlocal" "not" "or" "pass" "raise" "return"
    "try" "while" "with" "yield" "prompts"})

(defn- member-name? [s] (and (string? s) (re-matches #"[A-Za-z][A-Za-z0-9_]*" s)))

(defn- live-attributes [schemas]
  ;; The legacy alias keeps an exact identifier when normalized names collide.
  (into {}
        (keep (fn [[alias candidates]]
                (when (and (member-name? alias) (not (reserved-members alias)))
                  (when-let [exact (or (when (contains? schemas alias) alias)
                                       (when (= 1 (count candidates)) (first candidates)))]
                    [alias exact]))))
        (group-by #(str/replace % #"[^A-Za-z0-9_]" "_") (keys schemas))))

(defn- refresh-members!
  [mcp servers door fail! schemas async-tool]
  (let [before (members mcp)
        token (:session-tasks/token (meta door))
        rows (when door
               (for [[server {:strs [python_name catalog]}] (sort-by key servers)
                     :when (member-name? python_name)
                     [member exact] (if (contains? schemas server)
                                      (live-attributes (get schemas server))
                                      (get-in catalog ["tool" "attributes"]))
                     :when (and (string? exact) (member-name? member))]
                 [(symbol python_name member) [token server exact]]))
        routes (into {} rows)]
    (doseq [[qualified {:keys [route var]}] before
            :let [space (symbol (namespace qualified)) member (symbol (name qualified))]
            :when (and (not= route (routes qualified))
                       (= var (get (ns-interns space) member)))]
      (ns-unmap space member))
    (reset! mcp
            {:servers servers :schemas schemas
             :members
             (into {}
                   (keep (fn [[qualified [_ server exact :as route]]]
                           (let [space (symbol (namespace qualified)) member (symbol (name qualified))
                                 ns (or (find-ns space) (create-ns space))
                                 previous (get before qualified)
                                 current (get (ns-interns ns) member)
                                 active? (and (= route (:route previous)) (some? current) (= current (:var previous)))
                                 schema-row (get-in schemas [server exact])
                                 contract (get schema-row "input_schema")
                                 summary (get schema-row "description")]
                             (when (or active? (nil? current))
                               (let [binding (if active? (:binding previous) (Object.))
                                     v (if active? current
                                           (intern ns member
                                                   (with-meta
                                                     (async-tool (str qualified) (fn [& args]
                                                       (when-not (identical? binding (get-in @mcp [:members qualified :binding]))
                                                         (fail! "stale_binding" "The MCP tool is no longer available."))
                                                       (when (> (count args) 2)
                                                         (fail! "invalid_arguments" "Give at most two MCP argument maps."))
                                                       (tasks/completed
                                                        "mcp" (door {"server" server "tool" exact "exact" true
                                                                     "arguments" (apply arguments fail! args)}))))
                                                     {:vis/transient-tool true})))]
                                 (alter-meta! v assoc :doc summary :contract contract)
                                 [qualified {:id (str qualified) :route route :binding binding :var v
                                             :summary summary :contract contract :server server :exact exact}])))))
                   routes)})))

(defn refresh!
  "Refresh cached aliases from the new host slot and revoke stale routes."
  [mcp servers admitted fail! async-tool]
  (locking mcp
    (let [old @mcp
          retained (into {} (filter (fn [[server _]]
                                      (= (get-in servers [server "catalog"])
                                         (get-in old [:servers server "catalog"])))) (:schemas old))]
      (refresh-members! mcp servers (admitted mcp-id) fail! retained async-tool))))

(defn- call-mcp [mcp invoke fail! server tool args]
  (let [[server] (server! mcp fail! server)]
    (tasks/completed "mcp" (invoke {"server" server "tool" tool "arguments" args}))))

(defn- council-spec [spec]
  (let [reference #(or (tasks/council-reference %) %)]
    (if (map? spec)
      (reduce (fn [row key]
                (cond-> row
                  (contains? row key) (update key reference)))
              (reduce (fn [row key]
                        (cond-> row
                          (vector? (get row key)) (update key #(mapv reference %))))
                      spec [:after "after"])
              [:child "child"])
      spec)))

(defn wrap [mcp id invoke admitted fail!]
  (case id
    "session.mcp_call"
    (fn [server tool & args]
      (when (> (count args) 2) (fail! "invalid_arguments" "Give at most two MCP argument maps."))
      (call-mcp mcp invoke fail! server tool (apply arguments fail! args)))

    "council.run"
    (fn [specs]
      (let [reply (invoke (if (vector? specs) (mapv council-spec specs) (council-spec specs)))]
        (if (contains? reply "__vis_subagent_tasks__")
          (mapv #(tasks/council-task admitted %) (get reply "__vis_subagent_tasks__"))
          reply)))

    invoke))

(defn- mcp-door! [admitted fail!]
  (or (admitted mcp-id) (fail! "tool_not_bound" "The MCP service is not bound.")))

(def ^:private task-members '[run changed])

(defn placeholder?
  "Return true when the var only reports that the host bound no service."
  [v]
  (boolean (::placeholder (meta v))))

(defn- placeholder!
  [fail! member]
  (let [v (intern (or (find-ns 'council) (create-ns 'council)) member
                  (fn [& _] (fail! "unavailable" "No Council Task service is bound.")))]
    (alter-meta! v assoc ::placeholder true)))

(defn claim!
  "Mark a var as the binding of a host service."
  [v]
  (alter-meta! v dissoc ::placeholder))

(defn release!
  "Give the typed fault back to a Council Task name after the host removes its service."
  [fail! space member]
  (when (and (= 'council space) (some #{member} task-members))
    (placeholder! fail! member)))

(defn install!
  "Install derived MCP helpers and names whose host service is not available."
  [mcp admitted fail! async-tool]
  (intern 'vis 'mcp!
          (fn [requested]
            (let [[server] (server! mcp fail! requested)
                  door (mcp-door! admitted fail!)
                  reply (door {"server" server})
                  rows (get reply "tools")]
              (when-not (vector? rows)
                (fail! "mcp_catalog" "The MCP server did not return a tool catalog."))
              (locking mcp
                (let [{:keys [servers schemas]} @mcp
                      schemas (assoc schemas server (into {} (keep (fn [row]
                                                                     (when (string? (get row "name"))
                                                                       [(get row "name") row]))) rows))]
                  (refresh-members! mcp servers door fail! schemas async-tool)))
              (mapv #(get % "name") rows))))
  (intern 'vis 'mcp-prompts
          (fn [server & [opts]]
            (call-mcp mcp (mcp-door! admitted fail!) fail! server "prompts/list" (arguments fail! opts))))
  (intern 'vis 'mcp-prompt
          (fn [server prompt & [opts]]
            (let [args (arguments fail! opts)]
              (call-mcp mcp (mcp-door! admitted fail!) fail! server "prompts/get"
                        (cond-> {"name" prompt} (seq args) (assoc "arguments" args))))))
  (doseq [member task-members] (placeholder! fail! member)))
