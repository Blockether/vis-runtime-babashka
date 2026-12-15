(ns session-tools
  "Named, revision-checked tool stubs over a single eager invoke lane."
  (:require [clojure.string :as str]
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

(defn- cancel! [peer ticket call result]
  (locking (:lock peer)
    (when (contains? @(:calls ticket) call)
      (swap! (:calls ticket) dissoc call)
      (when (contains? @(:pending peer) call)
        (swap! (:pending peer) assoc call {:kind :invoke})
        (reverse! peer {:op "invoke_cancel" :eval (:id ticket) :call call} {:kind :cancel}))
      (deliver result {"error" {"code" "cancelled" "message" "The tool call was cancelled."}})
      (wake! ticket)
      true)))

(defn- take! [peer ticket call result]
  (try
    (let [{:strs [value error]} @result]
      (when error (throw (ex-info (get error "message") {:code (get error "code")})))
      value)
    (finally
      ;; Keep a still-pending call registered after InterruptedException so cleanup sends its cancel.
      (when (realized? result)
        (locking (:lock peer) (swap! (:calls ticket) dissoc call))))))

(defn- invoke! [{:keys [lock active limits json] :as peer} revision tool args]
  (let [limit (get @limits "args_bytes")
        args (json-value args limit)
        raw (wire/encode! @json args limit false)
        bulk? (> (alength ^bytes raw) (min wire/bulk-bytes (- (get @limits "frame_bytes") 512)))
        fields (if bulk? {:args_blob {:bytes (alength ^bytes raw) :sha256 (state/sha256 raw)}} {:args args})
        result (promise)
        ticket *ticket*
        call (locking lock
               (when-not (and ticket (identical? ticket @active)
                              (identical? (:thread ticket) (Thread/currentThread))
                              (= revision (:revision ticket)) (nil? @(:interrupted ticket)))
                 (wire/fail! "stale_binding" "The tool does not belong to this eval and revision."))
               (when (>= (count @(:calls ticket)) (get @limits "pending_invokes"))
                 (wire/fail! "pending_limit" "Deref or cancel earlier calls first."))
               (when (> (swap! (:invokes ticket) inc) (get @limits "invokes_per_eval"))
                 (wire/fail! "invoke_limit" "Too many calls in this eval."))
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

(defn gather [& handles]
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

(defn- named [known m]
  (reduce-kv (fn [out k v]
               (let [name (cond (string? k) k (keyword? k) (subs (str k) 1)
                                :else (wire/fail! "invalid_args" "Use names in the keyword map."))
                     key (if (contains? known name) name (str/replace name "-" "_"))]
                 (when (contains? out key) (wire/fail! "invalid_args" "A named argument appears twice."))
                 (assoc out key v))) {} m))

(defn- normalize [params args]
  (let [positionals (filterv #(contains? #{"positional_only" "positional_or_keyword"} (get % "kind")) params)
        vararg (some #(when (= "var_positional" (get % "kind")) (get % "name")) params)
        known (into #{} (map #(get % "name")) params)
        tail (last args)
        ;; A lone map can be a positional value. Its recognized keys disambiguate it.
        options? (and (map? tail)
                      (or (>= (dec (count args)) (count positionals))
                          (let [keys (keys (named known tail))]
                            (and (seq keys) (every? known keys)))))
        values (if options? (butlast args) args)
        extra (drop (count positionals) values)
        kwargs (if options? (named known tail) {})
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

(defn- service-result [v]
  (if-let [error (get v "__vis_file_error__")]
    (wire/fail! (get error "kind") (get error "message"))
    (or (get-in v ["__vis_page__" "text"]) (when (get v "__vis_display__") (get v "value")) v)))

(def ^:private root-modes
  "Modes the access map gives a root."
  #{"read-only" "read-write"})

(defn- granted-roots
  "Match each granted root name to its path. A root without a grant stays out."
  [context]
  (let [grants (get-in context ["session" "access" "filesystem"])
        rows (get-in context ["filesystem" "roots"])]
    (when-not (and (or (nil? grants) (map? grants)) (or (nil? rows) (map? rows)))
      (wire/fail! "invalid_context" "Give the filesystem grants and roots as objects keyed by a root name."))
    (reduce-kv
     (fn [paths name mode]
       (when-not (contains? root-modes mode)
         (wire/fail! "invalid_context" (str "Give the granted root " name " the read-only or read-write mode.")))
       (let [path (get-in rows [name "path"])]
         (when-not (and (string? name) (string? path) (not (str/blank? path)))
           (wire/fail! "invalid_context" (str "The access map grants the root " name ", which has no path.")))
         (assoc paths name path)))
     {} (or grants {}))))

(defn configure!
  [{:keys [guest bindings spaces has-shell] :as peer} revision new-context tools]
  (let [shell? (every? (set (map #(get % "id") tools)) shell-services)
        rows (concat (mapcat #(tool-rows guest %) tools)
                     (when shell?
                       (for [[suffix f] processes/shell-api]
                         [(target guest (into [processes/shell-name] suffix)) {:fn f}])))
        docs (into {} (for [[[space member] tool] rows]
                        [(if (= space (ns-name guest)) (str member) (str space "/" member))
                         (str/replace (get tool "doc" "") "[secret:" "[secret ")]))
        facts {"names" (vec (keys docs)) "docs" docs}
        targets (map first rows)
        root-paths (granted-roots new-context)]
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
    (doseq [[[space member] {:strs [id doc params] :as tool}] rows]
      (let [space-ns (or (find-ns space) (create-ns space))
            v (intern space-ns member
                      (or (:fn tool)
                          (if (str/starts-with? id "session.")
                            (fn [& args] (service-result @(invoke! peer revision id (service-args id params args facts))))
                            (fn [& args] (invoke! peer revision id (normalize params args))))))]
        (when doc (alter-meta! v assoc :doc doc))
        (swap! spaces conj space)))
    (reset! bindings (set targets))
    (reset! has-shell shell?)
    (intern 'vis 'ctx new-context)
    (intern 'vis 'roots root-paths)))
