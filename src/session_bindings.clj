(ns session-bindings
  "Bind the host tool catalog to guest Vars."
  (:require [clojure.string :as str]
            [session-coordination :as coordination]
            [session-services :as services]
            [vis]))

(def ^:private file-error-codes
  #{"FileNotFoundError" "IsADirectoryError" "NotADirectoryError" "OSError"
    "PermissionError" "RuntimeError" "TypeError" "ValueError"})

(defn fail!
  ([code message] (fail! {"code" code "message" message}))
  ([{:strs [code message data] :as fault}]
   (throw (ex-info message (cond-> {:code code ::fault true}
                             (contains? fault "data") (assoc :data data)
                             (and (map? fault) (file-error-codes code)) (assoc :file/error-type code))))))

(defn- member? [s] (boolean (and (string? s) (re-matches #"[A-Za-z_][A-Za-z0-9_!?-]*" s))))

(defn- tool-name
  [id]
  (let [[_ space member] (re-matches #"(?:(.+)[./])?([^./]+)" id)
        space (or space "vis")]
    (when-not (and (member? member) (re-matches #"[a-zA-Z][a-zA-Z0-9_.-]*" space))
      (fail! "invalid_binding" "The tool ID cannot name a Clojure function."))
    [(symbol (str/replace space "_" "-")) (symbol (str/replace member "_" "-"))]))

(defn- key-name [k]
  (cond (string? k) k
        (and (keyword? k) (nil? (namespace k))) (name k)))

(defn- named-payload
  [params args]
  (let [positions (remove #(contains? #{"keyword_only" "var_positional" "var_keyword"} (get % "kind")) params)
        ;; A `var_keyword` parameter takes the names it does not declare, as Python `**spec`.
        open? (or (empty? params) (some #(= "var_keyword" (get % "kind")) params))
        aliases (into {} (mapcat (fn [{:strs [name aliases]}]
                                   (map (fn [alias] [alias name]) (cons name aliases)))) params)
        resolve-name #(let [k (key-name %)]
                        (or (get aliases k) (get aliases (some-> k (str/replace "-" "_")))
                            (when open? k)))
        tail (peek args)
        options? (and (map? tail) (or (> (count args) (count positions))
                                      (empty? tail)
                                      (every? resolve-name (keys tail))))
        positional (if options? (pop args) args)]
    (when (> (count positional) (count positions))
      (fail! "invalid_arguments" "Give the declared arguments and an optional final map."))
    (let [payload (reduce-kv (fn [out key value]
                               (let [k (resolve-name key)]
                                 (when (or (nil? k) (contains? out k))
                                   (fail! "invalid_arguments" "Use each declared argument name at most once."))
                                 (assoc out k value)))
                             (zipmap (map #(get % "name") positions) positional)
                             (if options? tail {}))]
      (when (some (fn [{:strs [name required]}] (and required (not (contains? payload name)))) params)
        (fail! "invalid_arguments" "Give all required arguments."))
      payload)))

(defn- parameters
  [contract]
  (let [params (get contract "parameters" [])]
    (when-not (and (vector? params)
                   (every? (fn [{:strs [name aliases kind] :as param}]
                             (and (map? param) (member? name)
                                  (or (nil? aliases) (and (vector? aliases) (every? member? aliases)))
                                  (contains? #{nil "positional_only" "positional_or_keyword" "keyword_only"
                                               "var_positional" "var_keyword"} kind)))
                           params)
                   (let [names (mapcat #(cons (get % "name") (get % "aliases")) params)]
                     (= (count names) (count (set names)))))
      (fail! "invalid_binding" "Give a contract with distinct named parameters."))
    params))

(defn- plan-tools
  [current mcp add remove]
  (let [ids (mapv #(get % "tool") add)
        planned (mapv (fn [{:strs [tool summary contract public_contract]}]
                        (let [target (or (services/public-target tool) (tool-name tool))]
                          {:id tool :target target :summary summary
                           :sdk-var (when (= "session.read_attachment" tool) #'vis/read-attachment)
                           :contract (if public_contract (services/public-contract target tool public_contract) contract)
                           :params (parameters contract) :token (Object.)})) add)
        replaced (into (set remove) ids)
        kept (apply dissoc current replaced)
        targets (set (map :target (vals kept)))
        old (into {} (map (juxt :target :var)) (vals current))
        aliases (coordination/members mcp)]
    (when (or (not= (count ids) (count (set ids)))
              (not= (count planned) (count (set (map :target planned))))
              (> (+ (count kept) (count planned)) 1024))
      (fail! "invalid_binding" "Give at most 1024 tools with distinct names."))
    (doseq [{[space member] :target :as row} planned]
      (let [v (some-> (find-ns space) ns-map (get member))
            referred? (and (= 'council space) (= 'clojure.core (some-> v meta :ns ns-name)))
            alias (get-in aliases [(symbol (str space) (str member)) :var])]
        (when (or (targets [space member])
                  (and v (not referred?) (not= v (:sdk-var row)) (not= v (old (:target row))) (not= v alias)
                       (not (coordination/placeholder? v))))
          (fail! "invalid_binding" "The tool name already has a binding."))))
    [kept planned replaced]))

(defn bind-tools!
  [tools mcp add remove invoke! async-tool]
  (let [current @tools
        [kept planned replaced] (plan-tools current mcp add remove)]
    (doseq [id replaced
            :let [{[space member] :target v :var sdk-var :sdk-var} (get current id)]
            :when (and v (not sdk-var) (= v (get (ns-interns space) member)))]
      (ns-unmap space member)
      (coordination/release! fail! space member))
    (reset! tools
            (into kept
                  (map (fn [{:keys [id target summary contract params token sdk-var] :as row}]
                         (let [[space member] target
                               invoke (fn [& args] (invoke! id token #(named-payload params (vec args))))
                               alias (get-in (coordination/members mcp) [(symbol (str space) (str member)) :var])
                               _ (when (and alias (= alias (get (ns-interns space) member)))
                                   (ns-unmap space member))
                               v (or sdk-var (intern (or (find-ns space) (create-ns space)) member
                                                       (async-tool (str space "/" member)
                                                                   (services/wrap id tools mcp invoke invoke! fail!))))]
                           (when-not sdk-var
                             (coordination/claim! v)
                             (alter-meta! v assoc :doc summary :contract contract))
                           [id (assoc row :var v)]))) planned))))

(defn bind-data!
  [guest slots data]
  (let [before @slots
        names (dissoc data "session_mcp_catalogs")]
    (when (or (> (count (merge before data)) 1024)
              (some (fn [name]
                      (let [sym (symbol name)]
                        (or (not (member? name)) (special-symbol? sym) (#{'nil 'true 'false} sym)
                            (and (not (contains? before name)) (contains? (ns-map guest) sym)))))
                    (keys names)))
      (fail! "invalid_binding" "Give distinct data names that do not replace guest definitions."))
    (doseq [[name value] names] (intern guest (symbol name) value))
    (swap! slots merge data)))

(defn context
  [slots]
  (let [{:strs [session filesystem_roots]} (get slots "session_context")]
    {:session session
     :roots (into {} (keep (fn [{:strs [name path]}]
                             (when (and (string? name) (string? path)) [(keyword name) path])))
                  (when (vector? filesystem_roots) (filter map? filesystem_roots)))}))
