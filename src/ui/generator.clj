(ns ui.generator
  "Build the SDK source from the pinned view schema and local UI templates."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(defn- read-text [root path]
  (slurp (fs/file root path) :encoding "UTF-8"))

;; The Vis reader used hash maps for schema objects, even for small objects.
(defn- schema-map-order [value]
  (cond (map? value) (apply hash-map (mapcat (fn [[key item]] [key (schema-map-order item)]) value))
        (vector? value) (mapv schema-map-order value)
        :else value))

(defn- view-schema [root]
  (let [pin (str/trim (read-text root "UPSTREAM"))
        {:keys [commit sha256]} (edn/read-string (read-text root "fixtures/vis/view-pin.edn"))
        path (fs/path root "fixtures/vis/view.json")
        digest (apply str (map #(format "%02x" %)
                               (.digest (MessageDigest/getInstance "SHA-256") (fs/read-all-bytes path))))]
    (when-not (and (= pin commit) (= sha256 digest))
      (throw (ex-info "The view schema copy does not match the Vis pin." {:pin pin :fixture-commit commit})))
    (schema-map-order (json/parse-string-strict (read-text root "fixtures/vis/view.json")))))

(defn- bounds [components]
  (into (sorted-map)
        (map (fn [{:strs [properties]}]
               [(get-in properties ["type" "const"])
                (into (sorted-map)
                      (keep (fn [[field rule]]
                              (when-let [limit (or (get rule "maxItems") (get rule "maxLength"))]
                                [field limit])))
                      properties)]))
        components))

(defn- render [text values]
  (str/replace text #"\{([a-z_]+)\}" (fn [[_ key]] (str (get values key)))))

(defn- source-text [components]
  (into {}
        (keep (fn [{:strs [properties]}]
                (let [checks (into {}
                                   (keep (fn [[field rule]]
                                           (when-let [text (get rule "x-vis-source-text")]
                                             (let [minimum (get rule "minLength")
                                                   maximum (get rule "maxLength")]
                                               [field [minimum maximum
                                                       (render text {"min" minimum "max" maximum})]]))))
                                   properties)]
                  (when (seq checks) [(get-in properties ["type" "const"]) checks]))))
        components))

(defn- builder-defaults [definitions]
  (into {}
        (keep (fn [[shape {:strs [required properties]}]]
                (let [defaults (into {}
                                     (keep (fn [field]
                                             (when-let [entry (find (get properties field) "default")]
                                               [field (val entry)])))
                                     required)]
                  (when (seq defaults) [shape defaults]))))
        definitions))

(defn- builders [definitions components templates notes]
  (->> (concat components (vals definitions))
       (mapcat #(get % "x-vis-builder"))
       (sort-by #(get % "name"))
       (mapv (fn [{:strs [name] :as row}]
               (cond-> (if-let [template (get templates name)]
                         (assoc row "template" template)
                         (dissoc row "template"))
                 (get notes name) (update "doc" str "\n\n" (get notes name)))))))

(defn- sdk-data [schema templates descriptor]
  (let [definitions (get schema "$defs")
        components (get-in definitions ["component" "oneOf"])
        errors (get schema "x-vis-declaration-errors")]
    {"item_defaults" (builder-defaults definitions)
     "node_bounds" (bounds components)
     "source_rules" (into {} (map #(vector % (select-keys (get-in definitions [% "x-vis-source"])
                                                          ["url_pattern" "probe_bytes"])))
                          ["picture" "media"])
     "source_text" (source-text components)
     "arrow_plan" (get-in schema ["x-vis-source-plans" "arrows"])
     "declaration_errors" {"live_view" (select-keys (get errors "live_view") ["header"])
                           "canvas_card" (get errors "canvas_card")}
     "builders" (builders definitions components templates (get descriptor "builder_notes"))}))

;; The legacy wire encoder copies objects into transient maps before encoding.
(defn- json-maps [value]
  (cond (map? value) (into {} (map (fn [[k v]] [k (json-maps v)])) value)
        (vector? value) (mapv json-maps value)
        :else value))

(defn- json-literal [value escape-slashes?]
  (let [encoded (json/generate-string value)]
    (json/generate-string (if escape-slashes? (str/replace encoded "/" "\\/") encoded))))

(defn- session-data [data]
  (update data "builders"
          (fn [rows]
            (mapv (fn [row]
                    (cond-> (dissoc row "python_call")
                      (contains? row "fields") (update "fields" #(mapv (fn [field] (dissoc field "python")) %))))
                  rows))))

(defn sources
  "Return file names and generated source for both SDKs."
  [root]
  (let [template #(read-text root (str "src/ui/" % ".clj.txt"))
        descriptor (json/parse-string-strict (read-text root "src/ui/descriptor.json"))
        data (sdk-data (view-schema root) (edn/read-string (read-text root "src/ui/templates.edn")) descriptor)
        builders (template "builders")
        ns-text (template "ns")
        plan (template "plan")
        header ";; Generated from the view schema.\n"]
    {"extension_ui.bb"
     (str header
          "(ns vis (:require [vis.extension :as extension] [cheshire.core]))\n"
          "(defn call [surface op opts] (if (= surface \"guest_media\") (extension/ui-media! op opts) (throw (ex-info \"Unknown UI operation.\" {}))))\n"
          ns-text
          "(def ^:private sdk-data ((if (find-ns 'cheshire.core) "
          "(resolve 'cheshire.core/parse-string) (requiring-resolve 'charred.api/read-json)) "
          (json-literal (json-maps data) true) "))\n"
          plan builders "\n(in-ns 'vis)\n")

     "session_ui.bb"
     (str header
          "(ns session-ui-naming (:require [cheshire.core :as json] [clojure.string :as str]))\n"
          "(def descriptor (json/parse-string " (json-literal descriptor false) "))\n"
          (template "naming") "\n"
          (template "session_port") "\n"
          ns-text
          "(def ^:private sdk-data (cheshire.core/parse-string " (json-literal (session-data data) false) "))\n"
          plan
          (-> builders
              (str/replace ";; The gateway supplies these fields as JSON before it loads this source."
                           ";; The runtime supplies these fields from the pinned view schema.")
              (str/replace #"vis/call\s+\"guest_media\"" "session-ui-port/request-media")))}))
