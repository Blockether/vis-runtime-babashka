(ns session-services
  "Project admitted file services and the tool catalog into the guest SDK."
  (:require [clojure.string :as str]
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
  (when (contains? signatures id)
    ['vis (symbol (subs id (count "session.")))]))

(def ^:private local-tools
  {'vis/all "Read one text window from a page."
   'vis/next-page "Read the next page, or return nil."
   'vis/pages "Read a vector of pages, including the first page."
   'vis/contract "Read the contract of an admitted tool."
   'vis/tools "List the public tool names."
   'vis/defs "List session definitions or read the source of a helper."
   'vis/gather "Run thunks together and return results in order."})

(defn- qualified-symbol [[space member]] (symbol (str space) (str member)))

(defn- public-rows [tools]
  (into (sorted-map)
        (keep (fn [[id {[space member] :target :as row}]]
                (when (and (not= "session.page" id) (not (str/starts-with? (name member) "_")))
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

(defn install-catalog!
  "Install the local catalog. Its data comes from the current binding table."
  [tools]
  (intern 'vis 'tools (fn [] (vec (sort (into (set (keys local-tools)) (keys (public-rows tools)))))))
  (intern 'vis 'contract (fn [target] (:contract (catalog-row (public-rows tools) target)))))

(defn- discovery-facts [tools]
  (let [rows (public-rows tools)]
    {"names" (mapv str (sort (into (set (keys local-tools)) (keys rows))))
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
      (throw (ex-info message {:code kind :file/error-type kind :session-sdk/fault true})))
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

(def ^:private grep-aliases
  {"path" "paths" "dir" "paths" "dirs" "paths"
   "max_results" "limit" "max_count" "limit" "max_matches" "limit"
   "glob" "include" "globs" "include" "includes" "include" "excludes" "exclude"
   "context_lines" "context" "regex" "is_regex" "hidden" "is_hidden" "files_only" "is_files_only"})

(defn- grep-spec [fail! spec]
  (when-not (map? spec) (fail! "invalid_arguments" "Give one grep options map."))
  (reduce-kv (fn [out key value]
               (let [key (option-key key)
                     key (get grep-aliases key key)]
                 (when (contains? out key) (fail! "invalid_arguments" "Use each grep option once."))
                 (assoc out key value))) {} spec))

(defn wrap
  "Wrap a binding without giving its public name any additional authority."
  [id tools invoke request! fail!]
  (letfn [(call [& args]
            (let [page-token (get-in @tools ["session.page" :token])]
              (decode (fn [request]
                        (when-not page-token (fail! "tool_not_bound" "The page service is not bound."))
                        (request! "session.page" page-token (constantly {"request" request})))
                      (apply invoke args))))]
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
      "session.show" (fn [& args] (apply call (path-value (vec args))))
      "session.edit" (fn [& args] (apply call (path-value (vec args))))
      "session.doc" (fn doc
                      ([] (doc nil))
                      ([target] (let [rows (public-rows tools)
                                      name (or (some-> (catalog-row rows target) :target qualified-symbol str)
                                               (target-name target))]
                                  (call {"facts" (discovery-facts tools) "target" name}))))
      "session.apropos" (fn apropos
                          ([] (apropos nil))
                          ([pattern] (apropos-result (invoke {"facts" (discovery-facts tools) "pattern" (str pattern)}))))
      invoke)))
