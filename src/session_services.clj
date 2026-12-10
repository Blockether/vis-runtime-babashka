(ns session-services
  "Project admitted file services and the tool catalog into the guest SDK."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [session-coordination :as coordination]
            [session-tasks :as tasks]
            [session-views :as views]
            [vis])
  (:import [java.nio.file Path]))

(def ^:private signatures
  {"session.ls" "[paths] [paths opts]"
   "session.grep" "[spec] [spec opts]"
   "session.show" "[path] [path start] [path start end] [path opts]"
   "session.edit" "[path old new] [path pairs]"
   "session.doc" "[] [target]"
   "session.apropos" "[] [pattern]"})

(defn public-target
  "Return the legacy name of a projected service."
  [id]
  (cond
    (contains? signatures id) ['vis (symbol (subs id (count "session.")))]
    (= "session.shell" id) ['vis 'bash]
    (views/member id) ['vis (views/member id)]
    (= "session.shell_operation" id) ['session '_shell-operation]
    (= "session.shell_wait" id) ['session '_shell-wait]
    :else (coordination/target id)))

(def ^:private local-tools
  {'vis/all "Read one text window from a page."
   'vis/next-page "Read the next page, or return nil."
   'vis/pages "Read a vector of pages, including the first page."
   'vis/contract "Read the contract of an admitted tool."
   'vis/tools "List the public tool names."
   'vis/defs "List session definitions or read the source of a helper."
   'vis/gather "Deref calls already in flight and return values in order."})

(defn- qualified-symbol [[space member]] (symbol (str space) (str member)))

(defn- public-rows [tools mcp]
  (into (into (sorted-map) (coordination/members mcp))
        (keep (fn [[id {[space member] :target :as row}]]
                (when (and (not (#{"session.page" "session.view_problems"} id)) (not (str/starts-with? (name member) "_")))
                  [(qualified-symbol [space member]) row])))
        @tools))

(defn- target-name [target]
  (cond (var? target) (let [{:keys [ns name]} (meta target)] (str (ns-name ns) "/" name))
        (map? target) (target-name (or (get target "name") (:name target)))
        :else (str target)))

(defn- catalog-row [rows target]
  (let [target (target-name target)]
    (or (get rows (symbol target))
        (get rows (symbol "vis" target))
        (some (fn [[_ row]] (when (= target (:id row)) row)) rows))))

(defn public-contract
  "Add the guest name and signature to host callable metadata."
  [target id metadata]
  (-> metadata
      (assoc "name" (str (qualified-symbol target)) "signature" (or (get signatures id) "[& args]"))
      (update "parameters" (fn [params]
                             (mapv #(if (contains? % "default_source") %
                                        (assoc % "default_source" (when (get % "default_is_none") "None")))
                                   params)))))

(defn- local-contract [summary target]
  (when (and (symbol? target) (namespace target))
    (when-let [{:keys [arglists]} (some-> (find-ns (symbol (namespace target)))
                                         (ns-resolve (symbol (name target))) meta)]
      (let [any {"kind" "any" "name" "Any"}
            args (apply max-key count arglists)
            required (into #{} (filter symbol?) (apply min-key count arglists))]
        {"version" 1 "name" (str target) "tag" "observation"
         "description" summary "signature" (str/join " " (map pr-str arglists))
         "parameters" (mapv (fn [arg]
                               {"name" (str arg) "type" any "kind" "positional_or_keyword"
                                "required" (contains? required arg)
                                "has_default" (not (contains? required arg))
                                "default_is_none" false "default_source" nil})
                             (filter #(and (symbol? %) (not= '& %)) args))
         "returns" any}))))

(defn- local-rows [tools]
  (let [ids (set (keys @tools))]
    (cond-> (into (merge local-tools (views/help-rows) (coordination/help-rows ids))
                  (map (fn [[member summary]] [(symbol "vis" (name member)) summary]))
                  (tasks/help-rows ids))
      (ids "session.attach") (assoc 'vis.ui/state "Read the current state of an app."))))

(defn install-catalog!
  "Install the local catalog. Its data comes from the current binding table."
  [tools mcp]
  (intern 'vis 'tools (fn [] (vec (sort (into (set (keys (local-rows tools))) (keys (public-rows tools mcp)))))))
  (intern 'vis 'contract
          (fn [target]
            (or (:contract (catalog-row (public-rows tools mcp) target))
                (let [target (symbol (target-name target))]
                  (when-let [summary (get (local-rows tools) target)]
                    (local-contract summary target)))))))

(defn- discovery-facts [tools mcp]
  (let [rows (public-rows tools mcp)
        local-tools (local-rows tools)]
    {"names" (mapv str (sort (into (set (keys local-tools)) (keys rows))))
     "service_names" (into {} (keep (fn [[nm {:keys [id]}]]
                                      (when (str/starts-with? id "session.") [id (str nm)]))) rows)
     "docs" (into (update-keys local-tools str)
                  (map (fn [[nm {:keys [summary contract]}]]
                         [(str nm) (or (get contract "description") summary)]))
                  rows)
     "calls" (into {} (map (fn [[nm {:keys [id contract]}]]
                             [(str nm) (if-let [sig (get signatures id)]
                                         (str "(" nm " " sig ")")
                                         (str nm (get contract "signature" "(…)")))])) rows)}))

(defn- decode [page-call value]
  (cond
    (vector? value) (mapv #(decode page-call %) value)
    (not (map? value)) value
    (contains? value "__vis_file_error__")
    (let [{:strs [kind message]} (get value "__vis_file_error__")]
      (throw (ex-info message {:code kind :file/error-type kind :session-bindings/fault true})))
    (contains? value "__vis_page__")
    (let [{:strs [text next_offset next all data]} (get value "__vis_page__")
          replay #(decode page-call (page-call %))]
      (with-meta (into (vis/->Page text next_offset (some? next)) (decode page-call data))
        {:vis/resume (when next #(replay next))
         :vis/window (when all #(replay (merge all %)))
         :vis/walk (when all #(replay (cond-> (assoc all "door" "page_pages")
                                        (some? %) (assoc "max_pages" %))))}))
    (contains? value "__vis_display__")
    (let [data (decode page-call (get value "value"))]
      (if (or (map? data) (vector? data))
        (vary-meta data assoc :vis/display (get value "__vis_display__"))
        data))
    (contains? value "__vis_print__")
    (do (when-some [text (get value "__vis_print__")] (println text))
        (decode page-call (get value "value")))
    :else (update-vals value #(decode page-call %))))

(defn- apropos-result [reply]
  (let [{:strs [value row_displays]} reply
        rows (mapv (fn [i row]
                     (with-meta (update-keys row keyword)
                       {:vis/display (get row_displays i)}))
                   (range) value)]
    (with-meta rows {:vis/display (get reply "__vis_display__")})))

(defn- path-value [value]
  (cond (instance? Path value) (str value)
        (map? value) (update-vals value path-value)
        (vector? value) (mapv path-value value)
        :else value))

(defn- option-key [k] (str/replace (if (keyword? k) (name k) (str k)) "-" "_"))

(defn- options [fail! opts]
  (when-not (or (nil? opts) (map? opts))
    (fail! "TypeError" "Give an options map."))
  (reduce-kv (fn [out key value]
               (let [key (option-key key)]
                 (when (contains? out key) (fail! "TypeError" "Give each option once."))
                 (assoc out key value))) {} (or opts {})))

(defn- decode-result [tools request! fail! value!]
  (let [page-token (get-in @tools ["session.page" :token])]
    (decode (fn [request]
              (when-not page-token (fail! "tool_not_bound" "The page service is not bound."))
              (request! "session.page" page-token (constantly {"request" request})))
            (value!))))

(defn admitted [tools request! fail! id]
  (when-let [token (get-in @tools [id :token])]
    (with-meta (fn [payload]
                 (decode-result tools request! fail! #(request! id token (constantly payload))))
      {:session-tasks/token token})))

(defn sdk-context
  "Give the SDK only the host services admitted for this block."
  [tools request! fail!]
  {:vis.internal.context/invoke (partial views/host-call (partial admitted tools request! fail!)
                                         (partial options fail!) fail!)})

(defn install-sdk!
  "Load local builders and install their host-facing operations."
  [tools mcp request! fail! async-tool]
  (let [admit (partial admitted tools request! fail!)]
    (tasks/install! (partial options fail!) fail!)
    (views/install-state! admit (partial options fail!) fail!)
    (coordination/install! mcp admit fail! async-tool)
    (install-catalog! tools mcp)
    (doseq [sym '[vis/all vis/next-page vis/pages vis/read-attachment vis/snapshot vis/send vis/logs
                  vis/wait vis/wait-first vis/result vis/mcp! vis/mcp-prompts vis/mcp-prompt
                  vis.ui/state vis.ui/events vis.ui/changed vis.ui/patch vis.ui/close
                  vis.ui/image vis.ui/media vis.ui/picture vis.ui.canvas/picture vis.ui.picture/type]]
      (alter-var-root (resolve sym) #(async-tool (str sym) %)))
    (alter-var-root (resolve 'vis/cancel)
                    (fn [cancel]
                      (let [cancel-task (async-tool "vis/cancel" cancel)]
                        (fn [handle]
                          (if-let [cancel-call (:vis/cancel-call (meta handle))]
                            (cancel-call)
                            (cancel-task handle))))))))

(defn refresh-mcp! [tools mcp slots request! fail! async-tool]
  (coordination/refresh! mcp (get slots "session_mcp_catalogs" {})
                         (partial admitted tools request! fail!) fail! async-tool))

(def ^:private grep-aliases
  {"path" "paths" "dir" "paths" "dirs" "paths"
   "max_results" "limit" "max_count" "limit" "max_matches" "limit"
   "glob" "include" "globs" "include" "includes" "include" "excludes" "exclude"
   "context_lines" "context" "literal" "is_literal" "hidden" "is_hidden" "files_only" "is_files_only"})

(defn- grep-spec [fail! spec]
  (when-not (map? spec) (fail! "invalid_arguments" "Give one grep options map."))
  (reduce-kv (fn [out key value]
               (let [key (option-key key)
                     key (get grep-aliases key key)]
                 (when (contains? out key) (fail! "invalid_arguments" "Use each grep option once."))
                 (assoc out key value))) {} spec))

(defn- show-range-value [value]
  ;; File ranges larger than the wire's safe integer limit select the same lines.
  (if (integer? value) (min value 9007199254740991) value))

(defn- show-arg [arg]
  (if (map? arg)
    (into {} (map (fn [[key value]]
                    [key (if (#{"start" "end" "limit"} (option-key key))
                           (show-range-value value)
                           value)])) arg)
    (show-range-value arg)))

(defn wrap
  "Wrap a binding without giving its public name any additional authority."
  [id tools mcp invoke request! fail!]
  (let [decode! (partial decode-result tools request! fail!)
        admitted (partial admitted tools request! fail!)
        call (fn [& args] (decode! #(apply invoke args)))
        options (partial options fail!)]
    (case id
      "session.ls" (fn ([] (call))
                     ([paths] (call {"paths" (path-value paths)}))
                     ([paths opts] (call {"paths" (path-value paths) "options" (update-keys opts option-key)})))
      "session.grep" (fn grep
                       ([spec] (call (grep-spec fail! (path-value spec))))
                       ([spec opts] (let [page (grep spec)
                                          opts (update-keys opts option-key)]
                                      (if (contains? opts "max_pages")
                                        (vis/all page (get opts "max_pages")) page))))
      "session.show" (fn [& args]
                       (let [args (path-value (vec args))]
                         (apply call (if (seq args) (into [(first args)] (map show-arg) (rest args)) args))))
      "session.edit" (fn [& args] (apply call (path-value (vec args))))
      "session.doc" (fn doc
                      ([] (doc nil))
                      ([target] (let [row (catalog-row (public-rows tools mcp) target)
                                      name (or (some-> row :target qualified-symbol str)
                                               (target-name target))]
                                  (if (:exact row)
                                    (or (when-let [summary (:summary row)]
                                          (str summary "\n\nInput schema: "
                                               (json/generate-string (:contract row))))
                                        (call {"facts" (discovery-facts tools mcp)
                                               "target" (str (namespace (symbol name)) "." (:exact row))}))
                                    (call {"facts" (discovery-facts tools mcp) "target" name})))))
      "session.apropos" (fn apropos
                          ([] (apropos nil))
                          ([pattern] (apropos-result (invoke {"facts" (discovery-facts tools mcp) "pattern" (str pattern)}))))
      "session.shell" (tasks/wrap-shell call admitted options path-value fail!)
      "session.attach" (views/wrap id (fn [payload] (decode! #(views/attachment-reply payload (invoke payload))))
                                   options fail!)
      (if (views/member id) (views/wrap id call options fail!)
          (coordination/wrap mcp id
                             (fn [& args]
                               (let [reply (apply call args)]
                                 (if (and (map? reply) (map? (get reply "__vis_host_task__")))
                                   (tasks/host-task admitted (get reply "__vis_host_task__"))
                                   reply)))
                             admitted fail!)))))
