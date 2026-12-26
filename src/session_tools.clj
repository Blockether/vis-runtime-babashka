(ns session-tools
  "Named, revision-checked tool stubs over a single eager invoke lane."
  (:require [clojure.repl :as repl]
            [clojure.string :as str]
            [session-context :as context]
            [session-eval :as guest-eval]
            [session-results :as results]
            [session-state :as state]
            [vis.internal.session-process :as processes]
            [session-wire :as wire])
  (:import [clojure.lang IDeref]
           [java.util.concurrent ArrayBlockingQueue]))

(def ^:dynamic *ticket* nil)

(defn json-value
  "Normalize bounded native data. Unsupported eval values can still be displayed."
  [value max-bytes]
  (let [nodes (volatile! 16384) bytes (volatile! max-bytes)
        large! #(wire/fail! "value_limit" "The value exceeds its limit.")
        text (fn [s]
               (when (or (> (count s) @bytes) (neg? (vswap! bytes - (wire/size s)))) (large!))
               s)]
    (letfn [(encode [x depth]
              (when (or (> depth 32) (neg? (vswap! nodes dec))) (large!))
              (let [child #(encode % (inc depth))]
                (cond
                  (or (nil? x) (boolean? x)) x
                  (integer? x) (if (<= (- wire/max-id) x wire/max-id) x (large!))
                  (number? x) (let [n (double x)] (if (Double/isFinite n) n (large!)))
                  (string? x) (text x)
                  (keyword? x) (text (subs (str x) 1))
                  (or (symbol? x) (char? x) (uuid? x)) (text (str x))
                  (map? x) (reduce-kv (fn [m k v]
                                       (let [key (cond (keyword? k) (subs (str k) 1)
                                                       (or (symbol? k) (string? k) (number? k)) (str k)
                                                       :else (wire/fail! "value_type" "A JSON key must be text."))]
                                         (when (contains? m key)
                                           (wire/fail! "value_type" "Duplicate JSON key after normalization."))
                                         (assoc m (text key) (child v)))) {} x)
                  (and (coll? x) (not (record? x))) (mapv child x)
                  :else (wire/fail! "value_type" "This value is not JSON data."))))]
      (encode value 0))))

(defn- next-id! [{:keys [pending reverse-id]}]
  (when (>= (count @pending) 128) (wire/fail! "pending_limit" "Too many unsettled tool messages."))
  (let [id (swap! reverse-id inc)]
    (when-not (wire/id? id) (wire/fail! "id_limit" "The peer ran out of IDs."))
    id))

(defn- reverse! [peer frame entry]
  (let [id (next-id! peer)]
    (when-not (wire/send! peer (if (= :invoke (:kind entry)) :invoke :urgent) (assoc frame :id id) false)
      (wire/fail! "backlog_limit" "The invoke does not fit in the send queue."))
    (swap! (:pending peer) assoc id entry)
    id))

(defn- wake! [{:keys [^ArrayBlockingQueue updates]}]
  (.offer updates true))

(defn- cancel! [{:keys [lock] :as peer} ticket call result]
  (locking lock
    (when (contains? @(:calls ticket) call)
      (swap! (:calls ticket) dissoc call)
      (when (contains? @(:pending peer) call)
        (swap! (:pending peer) assoc call {:kind :invoke})
        (reverse! peer {:op "invoke_cancel" :eval (:id ticket) :call call} {:kind :cancel}))
      (deliver result {"error" {"code" "cancelled" "message" "The tool call was cancelled."}})
      (wake! ticket)
      true)))

(defn- take! [{:keys [lock]} ticket call result]
  (try
    (let [{:strs [value error]} @result]
      (when error (throw (ex-info (get error "message") {:code (get error "code")})))
      value)
    (finally
      ;; Keep a still-pending call registered after InterruptedException so cleanup sends its cancel.
      (when (realized? result)
        (locking lock (swap! (:calls ticket) dissoc call))))))

(defn- invoke! [{:keys [lock active limits json] :as peer} revision tool args & [fold-span]]
  (let [limit (get @limits "args_bytes")
        args (json-value args limit)
        raw (wire/encode! @json args limit false)
        bulk? (> (alength ^bytes raw) (min wire/bulk-bytes (- (get @limits "frame_bytes") 512)))
        fields (cond-> (if bulk? {:args_blob {:bytes (alength ^bytes raw) :sha256 (state/sha256 raw)}} {:args args})
                 fold-span (assoc :fold_span fold-span))
        result (promise)
        ticket *ticket*
        ;; A call past the pending limit waits for a reply to free a slot.
        _ (while (locking lock
                   (and ticket (identical? ticket @active) (nil? @(:interrupted ticket))
                        (>= (count (remove realized? (vals @(:calls ticket))))
                            (get @limits "pending_invokes"))))
            (.take ^ArrayBlockingQueue (:updates ticket)))
        call (locking lock
               (when-not (and ticket (identical? ticket @active)
                              (identical? (:thread ticket) (Thread/currentThread))
                              (= revision (:revision ticket)) (nil? @(:interrupted ticket)))
                 (wire/fail! "stale_binding" "The tool does not belong to this eval and revision."))
               (let [id (reverse! peer (merge {:op "invoke" :eval (:id ticket) :revision revision :tool tool} fields)
                                  {:kind :invoke :result result :ticket ticket :tool tool})]
                 (swap! (:calls ticket) assoc id result)
                 (when bulk? (reset! (:running ticket) false))
                 id))]
    (when bulk?
      ;; Do not interrupt a producer halfway through a stream. The reader can
      ;; ack an interrupt, and the watchdog still bounds a stalled peer.
      (wire/send-bulk! peer call raw)
      (wire/send-bulk! peer call (byte-array 0))
      (locking lock
        (reset! (:running ticket) true)
        (when @(:interrupted ticket) (throw (InterruptedException.)))))
    (with-meta (reify IDeref (deref [_] (take! peer ticket call result)))
      {::cancel #(cancel! peer ticket call result) ::ticket ticket ::result result})))

(def ^:private shell-services
  #{"session.shell" "session.shell_wait" "session.shell_operation"})

(defn shell-invoker [peer revision]
  (when @(:has-shell peer)
    (fn [tool args]
      (when-not (contains? shell-services tool)
        (wire/fail! "invalid_tool" "Expected a shell service."))
      @(invoke! peer revision tool args))))

(defn cancel-handle [handle]
  (when-let [f (::cancel (meta handle))] (f)))

(defn- waits? [x]
  (or (instance? IDeref x) (instance? java.util.concurrent.Future x)))

(defn install-deref!
  "Let `@` before a tool call work for each tool: a value that needs no wait is its own result."
  []
  (alter-var-root #'clojure.core/deref
                  (fn [wait]
                    (fn
                      ([x] (if (waits? x) (wait x) x))
                      ([x ms value] (if (waits? x) (wait x ms value) x))))))

(defn- gather-handles
  "Wait for tool handles from this evaluation and return results in order."
  [handles]
  (let [ticket *ticket*
        results (mapv #(when (identical? ticket (::ticket (meta %))) (::result (meta %))) handles)]
    (when-not (and ticket (every? some? results))
      (wire/fail! "invalid_handle" "Gather accepts tool handles from this eval."))
    (try
      (loop []
        (if-let [failed (some (fn [[handle result]]
                                (when (and (realized? result) (contains? @result "error")) handle))
                              (map vector handles results))]
          @failed
          (if (every? realized? results)
            (mapv deref handles)
            (do (.take ^ArrayBlockingQueue (:updates ticket)) (recur)))))
      (catch Throwable e
        (doseq [handle handles] (cancel-handle handle))
        (throw e)))))

(defn gather
  "Wait for the calls of this evaluation and return their results in order. A result that
  needs no wait goes through as it is, so each tool call can be an argument."
  [& calls]
  (let [handle? #(contains? (meta %) ::ticket)
        results (zipmap (filter handle? calls) (gather-handles (filter handle? calls)))]
    (mapv #(cond (handle? %) (get results %) (waits? %) (deref %) :else %) calls)))

(defn close-calls! [peer ticket]
  (let [calls @(:calls ticket)]
    (doseq [[call result] (sort-by key calls)] (cancel! peer ticket call result))
    (count calls)))

(defn reverse-reply!
  [{:keys [pending limits json]} {:strs [id value error] :as frame}]
  (let [{:keys [kind result ticket tool]} (get @pending id)]
    (when-not (and kind (or (= #{"id" "value"} (set (keys frame)))
                            (and (= #{"id" "error"} (set (keys frame)))
                                 (map? error) (string? (get error "code")) (string? (get error "message"))))
                   (or (not= kind :cancel) error (contains? #{"accepted" "already_done"} value)))
      (wire/fail! "invalid_frame" "Unknown or malformed tool reply."))
    (wire/encode! @json (if error error value) (get @limits "tool_result_bytes") false)
    (swap! pending dissoc id)
    (when result
      ;; A language report prints short. The value keeps every key.
      (deliver result (if error frame (assoc frame "value" (results/hint tool value))))
      (wake! ticket))))

(defn open-reply! [{:keys [pending limits input] :as peer} {:strs [id value_blob] :as frame}]
  (when-not (and (= #{"id" "value_blob"} (set (keys frame)))
                 (= :invoke (:kind (get @pending id)))
                 (pos-int? (get value_blob "bytes")))
    (wire/fail! "invalid_frame" "Only a pending invoke may open a result stream."))
  (state/open-input! peer id value_blob (get @limits "tool_result_bytes"))
  (swap! input assoc :reply id))

(defn finish-reply! [{:keys [json] :as peer} {:keys [reply] :as stream}]
  (when reply
    (reverse-reply! peer {"id" reply "value" (wire/parse-value! @json (wire/decode (state/read-blob! stream)))})))

(defn- wire-name [k]
  (cond (string? k) k (keyword? k) (subs (str k) 1)))

(defn- argument-name [known aliases k]
  (when-let [key (wire-name k)]
    (let [alias (str/replace key "-" "_")]
      (cond (contains? known key) key
            (nil? aliases) alias
            (and (keyword? k) (contains? aliases alias)) alias
            :else key))))

(defn- named [known aliases m]
  (reduce-kv (fn [out k v]
               (let [key (or (argument-name known aliases k)
                             (wire/fail! "invalid_args" "Use names in the keyword map."))]
                 (when (contains? out key) (wire/fail! "invalid_args" "A named argument appears twice."))
                 (assoc out key v))) {} m))

(defn- normalize [params args & [open?]]
  (let [positionals (filterv #(contains? #{"positional_only" "positional_or_keyword"} (get % "kind")) params)
        vararg (some #(when (= "var_positional" (get % "kind")) (get % "name")) params)
        known (into #{} (map #(get % "name")) params)
        tail (last args)
        supplied (dec (count args))
        ;; Open schemas keep literal wire keys. Alias only unfilled parameters.
        aliases (when (and open? (map? tail))
                  (let [counts (frequencies (for [k (keys tail) :when (keyword? k)]
                                              (str/replace (wire-name k) "-" "_")))
                        available (into #{} (for [{:strs [name kind]} params
                                                  :when (and (#{"keyword_only" "positional_or_keyword"} kind)
                                                             (= 1 (get counts name)))]
                                              name))]
                    (reduce disj available (concat (map wire-name (keys tail))
                                                   (map #(get % "name") (take supplied positionals))))))
        ;; Inspect keys without changing or validating a possible positional map.
        options? (and (map? tail)
                      (or (>= supplied (count positionals))
                          (let [names (map #(argument-name known aliases %) (keys tail))]
                            (if open?
                              (and (every? some? names)
                                   (every? (set names)
                                           (keep #(when (get % "required") (get % "name"))
                                                 (drop supplied positionals))))
                              (and (seq names) (every? known names))))))
        values (if options? (butlast args) args)
        extra (drop (count positionals) values)
        kwargs (if options? (named known aliases tail) {})
        pairs (map #(vector (get %1 "name") %2) positionals values)]
    (when (and (seq extra) (not vararg)) (wire/fail! "invalid_args" "Too many positional arguments."))
    (reduce (fn [m [k v]]
              (when (contains? m k) (wire/fail! "invalid_args" "An argument was passed twice."))
              (assoc m k v)) kwargs (cond-> (vec pairs) (seq extra) (conj [vararg (vec extra)])))))

(defn- segment? [x]
  (and (string? x) (<= 1 (wire/size x) 128) (re-matches #"[A-Za-z_][A-Za-z0-9_!?*+<>=.-]*" x)))

(defn- target [guest path]
  (if (= 1 (count path)) [(ns-name guest) (symbol (first path))]
      [(symbol (str/join "." (butlast path))) (symbol (last path))]))

(defn- valid-param? [{:strs [name kind required] :as param}]
  (and (= #{"name" "kind" "required"} (set (keys param))) (segment? name) (boolean? required)
       (contains? #{"positional_only" "positional_or_keyword" "var_positional" "keyword_only" "var_keyword"} kind)))

(defn- tool-rows [guest {:strs [id path params doc] :as tool}]
  (when-not (and (map? tool) (every? #{"id" "path" "params" "doc"} (keys tool))
                 (string? id) (<= 1 (wire/size id) 128)
                 (vector? path) (seq path) (every? segment? path)
                 (vector? params) (every? valid-param? params)
                 (= (count params) (count (set (map #(get % "name") params))))
                 (or (not (contains? tool "doc")) (string? doc)))
    (wire/fail! "invalid_tool" "Invalid tool declaration."))
  (cond
    (shell-services id) []
    (str/starts-with? id "session.")
    (let [member (subs id 8)
          public (get {"app_open" ["app" "open"] "app_operation" ["app" "operation"]
                       "task_wait" ["task" "wait"] "task_operation" ["task" "operation"]
                       "view_media" ["view" "media"]} member [(str/replace member "_" "-")])]
      [[(target guest public) tool]])
    :else [[(target guest path) tool]]))

(defn- service-args [id params args facts]
  (case id
    "session.grep" (if (string? (first args))
                     (normalize params (list (assoc (or (second args) {}) :query (first args))))
                     (normalize params args))
    ("session.doc" "session.apropos") (normalize params (cons facts args))
    (normalize params args)))

(defn- service-result
  "Decode the contract envelopes at any depth. No reserved key reaches the guest."
  [v]
  (cond (vector? v) (mapv service-result v)
        (not (map? v)) v
        (contains? v "__vis_file_error__")
        (let [error (get v "__vis_file_error__")]
          (wire/fail! (get error "kind") (get error "message")))
        (contains? v "__vis_bytes__") (.decode (java.util.Base64/getDecoder) ^String (get v "__vis_bytes__"))
        (contains? v "__vis_page__") (get-in v ["__vis_page__" "text"])
        (contains? v "__vis_print__") (do (when-some [text (get v "__vis_print__")] (print (str text "\n")) (flush))
                                          (service-result (get v "value")))
        (contains? v "__vis_display__") (service-result (get v "value"))
        :else (update-vals v service-result)))

(defn- read-attachment
  "Read one attachment as bytes. A large read comes in chunks: each answer names
   the cursor of the next one, and the last answer is the plain base64 rest."
  [peer revision id args]
  (loop [args args parts []]
    (let [value (service-result @(invoke! peer revision id args))]
      (if (and (map? value) (contains? value "__vis_attachment_next__"))
        (recur {"target" {"__vis_attachment_next__" (get value "__vis_attachment_next__")}}
               (conj parts (get value "data")))
        (cond (string? value) (.decode (java.util.Base64/getDecoder) ^String (apply str (conj parts value)))
              (bytes? value) value
              :else value)))))

;; The session owns this interpreter. Keep normal source lookup for file-backed vars.
(defonce ^:private original-source repl/source-fn)

(defn- session-source [sym]
  (or (::source (meta (resolve sym))) (original-source sym)))

(def ^:private shell-help
  {[] ['([command] [command opts]) "Start a shell job. Options include :wait, :tty and :stdin-open."]
   ["list"] ['([] [opts]) "List job IDs or summaries with :summary true."]
   ["get"] ['([id]) "Look up a shell job by ID."]
   ["remove"] ['([id]) "Remove a finished job and its log."]
   ["wait"] ['([jobs] [jobs opts]) "Wait for jobs with :mode :first or :all and a :timeout in seconds."]
   ["output"] ['([job]) "Read the whole :stdout and :stderr so far, also while the job runs."]
   ["send"] ['([job text] [job text opts]) "Send text to a job. Pass :eof true to close input."]
   ["cancel"] ['([job]) "Cancel a shell job."]})

(defn- tool-help [{:strs [id params doc]}]
  (let [params (if (#{"session.doc" "session.apropos"} id) (rest params) params)
        groups (group-by #(get % "kind") params)
        positional (filter #(#{"positional_only" "positional_or_keyword"} (get % "kind")) params)
        required? #(get % "required")
        names #(map (fn [p] (symbol (get p "name"))) %)
        args (vec (names positional))
        keywords (groups "keyword_only")
        rest-name (first (names (groups "var_positional")))
        options (cond (seq keywords) {:keys (vec (names keywords))}
                      (groups "var_keyword") 'opts)
        required (map #(str ":" (get % "name")) (filter required? keywords))
        arities (for [n (range (count (filter required? positional)) (inc (count args)))
                      opts (cond (or rest-name (nil? options)) [nil]
                                 (seq required) [options]
                                 :else [nil options])]
                  (cond-> (subvec args 0 n)
                    opts (conj opts)
                    rest-name (conj '& rest-name)))]
    [(if (= id "session.grep") '([query] [query opts] [spec]) arities)
     (str (if (str/blank? doc) (str "Call " id ".") doc)
          (when (and rest-name options)
            (str " Pass options in a final map"
                 (when (seq keywords) (str " with " (str/join ", " (map #(str ":" %) (names keywords)))))
                 "."))
          (when (seq required) (str " Required keys: " (str/join ", " required) ".")))]))

(defn- describe! [v public [arglists doc]]
  (let [doc (str/replace doc "[secret:" "[secret ")
        source (str ";; Generated binding for " public "\n"
                    "(defn " (:name (meta v)) "\n  " (str/replace (pr-str doc) #"(?<!\\)\\n" "\n") "\n"
                    (str/join "\n" (for [args arglists]
                                     (str "  (" (pr-str args) " ...)"))) ")")]
    (alter-meta! v assoc :doc doc :arglists (apply list arglists) ::source source)))

(defn install-source! []
  (alter-var-root #'repl/source-fn (constantly session-source))
  (describe! (ns-resolve 'vis 'cancel) 'vis/cancel ['([handle]) "Cancel a tool handle."])
  (describe! (ns-resolve 'vis 'defs) 'vis/defs ['([] [name]) "List session definitions or inspect one by name."]))

(defn configure!
  [{:keys [guest bindings spaces has-shell] :as peer} revision new-context tools]
  (let [root-paths (context/roots new-context)
        shell? (every? (set (map #(get % "id") tools)) shell-services)
        bindings-and-tools
        (concat (mapcat #(tool-rows guest %) tools)
                (when shell?
                  (for [[suffix f] processes/shell-api]
                    [(target guest (into [processes/shell-name] suffix)) {:fn f :help (shell-help suffix)}])))
        rows (for [[key tool] bindings-and-tools]
               [key (if (:help tool) tool (assoc tool :help (tool-help tool)))])
        docs (into {} (for [[[space member] tool] rows]
                        [(if (= space (ns-name guest)) (str member) (str space "/" member))
                         (str/replace (second (:help tool)) "[secret:" "[secret ")]))
        facts {"names" (vec (keys docs)) "docs" docs}
        targets (map first rows)]
    (when (or (not= (count tools) (count (set (map #(get % "id") tools))))
              (not= (count targets) (count (set targets))))
      (wire/fail! "binding_collision" "Two tools claim the same name."))
    (doseq [[space member :as key] targets]
      (let [space-ns (find-ns space)]
        (when (or (and space-ns (not (contains? @spaces space)))
                  (and space-ns (not (contains? @bindings key)) (ns-resolve space-ns member)))
          (wire/fail! "binding_collision" (str "A binding already exists at " space "/" member ".")))))
    (doseq [[space member :as key] @bindings :when (not (some #{key} targets))]
      (when-let [space-ns (find-ns space)] (ns-unmap space-ns member)))
    (doseq [[[space member] {:strs [id params] :as tool}] rows]
      (let [space-ns (or (find-ns space) (create-ns space))
            v (intern space-ns member
                      (or (:fn tool)
                          (cond
                            (= id "session.read_attachment")
                            (fn [& args] (read-attachment peer revision id (normalize params args)))
                            (= id "session.fold_session")
                            (fn fold [& args]
                              (let [proof (guest-eval/fold-span fold (second args))]
                                (service-result @(invoke! peer revision id (normalize params args) proof))))
                            (str/starts-with? id "session.")
                            (fn [& args] (service-result @(invoke! peer revision id (service-args id params args facts))))
                            :else
                            ;; Open schemas may define both page-size and page_size.
                            (let [open? (some #(= "var_keyword" (get % "kind")) params)]
                              (fn [& args] (invoke! peer revision id (normalize params args open?)))))))]
        (describe! v (if (= space (ns-name guest)) member (symbol (str space) (str member)))
                   (:help tool))
        (swap! spaces conj space)))
    (reset! bindings (set targets))
    (reset! has-shell shell?)
    (intern 'vis 'ctx new-context)
    (intern 'vis 'roots root-paths)))
