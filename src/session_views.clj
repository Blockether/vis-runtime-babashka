(ns session-views
  "Load local view builders and project the admitted attachment services."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [session-tasks :as tasks])
  (:import [java.nio.file Path]
           [java.util Base64]))

(defn- public-help []
  (into {}
        (for [space (all-ns)
              :let [space-name (str (ns-name space))]
              :when (or (= "vis.ui" space-name) (str/starts-with? space-name "vis.ui."))
              [member v] (ns-publics space)
              :let [{:keys [doc no-doc]} (meta v)]
              :when (and (seq doc) (not no-doc))]
          [(symbol space-name (str member)) doc])))

(def ^:private ui-source
  (delay
    (let [resource (or (io/resource "session_ui.bb")
                       (throw (ex-info "The package has no session view SDK." {})))]
      (load-file (.getAbsolutePath (io/file resource)))
      {:media-port (ns-resolve 'session-ui-port '*request-media*)
       :help (public-help)})))

(defn load-ui! [] @ui-source)

(defn help-rows [] (:help @ui-source))

(defn with-media-port
  "Bind the media port to the admitted service for this eval."
  [admitted fail! run]
  (with-bindings {(:media-port @ui-source) (fn [operation request]
                               (if-let [invoke (admitted "session.view_media")]
                                 (let [data (get request "data")
                                       request (cond
                                                 (bytes? data) (assoc (dissoc request "data") "base64"
                                                                      (.encodeToString (Base64/getEncoder) ^bytes data))
                                                 (instance? Path data) (assoc (dissoc request "data") "path" (str data))
                                                 (contains? request "data") (fail! "TypeError" "Give a path or bytes for media.")
                                                 :else request)]
                                   (get (invoke {"operation" operation "request" request}) "fields"))
                                 (fail! "unavailable" "No UI media service is bound.")))}
    (run)))

(def ^:private names
  {"session.attach" 'attach
   "session.list_attachments" 'attachments
   "session.get_attachment" 'attachment
   "session.read_attachment" 'read-attachment
   "session.show_attachment" 'show-attachment})

(defn member [id] (get names id))

(defn- app-source [id] {"app" {"op" "state" "view_id" id}})

(defn- attach!
  [invoke options fail! source opts]
  (let [opts (options opts)
        opts (reduce (fn [m k] (cond-> m (instance? Path (get m k)) (update k str)))
                     opts ["source" "path" "file" "src"])
        source (cond
                 (instance? Path source) (str source)
                 (bytes? source) {"base64" (.encodeToString (Base64/getEncoder) ^bytes source)}
                 (map? source) (options source)
                 :else source)
        source (cond
                 (not (map? source)) source
                 (contains? source "path") (some-> (get source "path") str)
                 (or (contains? source "data") (contains? source "base64"))
                 (cond-> (select-keys source ["base64" "filename"])
                   (bytes? (get source "data"))
                   (assoc "base64" (.encodeToString (Base64/getEncoder) ^bytes (get source "data"))))
                 :else
                 (do (when (seq opts) (fail! "TypeError" "An app attachment does not take options."))
                     (if-let [id (get source "view_id")]
                       (app-source id)
                       {"app" {"op" "open"
                               "view" (walk/postwalk #(if (map? %) (options %) %)
                                                     (dissoc source "session_id"))}})))]
    (invoke (cond-> {"source" source} (seq opts) (assoc "options" opts)))))

(defn attachment-reply
  "Keep the transcript clear for a model-only attachment."
  [payload reply]
  (let [audience (get-in payload ["options" "audience"])]
    (cond-> reply
      (and (contains? reply "__vis_print__")
           (string? audience)
           (= "model" (str/lower-case (str/trim audience))))
      (assoc "__vis_print__" nil))))

(defn- target! [options target]
  (if (map? target) (select-keys (options target) ["id" "filename"]) target))

(defn- reader [invoke options decode]
  (fn read-artifact
    ([target] (read-artifact target nil))
    ([target version]
     (let [version (if (map? version) (get (options version) "version") version)]
       (decode (invoke (cond-> {"target" (target! options target)}
                         (some? version) (assoc "version" version))))))))

(defn wrap
  "Keep the legacy names and attachment result types."
  [id invoke options fail!]
  (case id
    "session.attach" (fn attach
                       ([source] (attach source nil))
                       ([source opts] (attach! invoke options fail! source opts)))
    "session.list_attachments" (fn attachments
                                 ([] (invoke {}))
                                 ([filename] (invoke (if (map? filename) (options filename)
                                                         {"filename" filename}))))
    "session.get_attachment" (reader invoke options #(update-keys % (fn [key] (str/replace key "-" "_"))))
    "session.read_attachment" (reader invoke options (fn [^String data] (.decode (Base64/getDecoder) data)))
    "session.show_attachment" (reader invoke options #(zipmap ["id" "filename" "media_type" "size"] %))))

(defn install-state! [admitted options fail!]
  (intern 'vis.ui 'state
          (fn [app]
            (let [id (if (map? app) (get (options app) "view_id") app)]
              (when-not (and (string? id) (seq id))
                (fail! "invalid_arguments" "Give an app handle or view ID."))
              (if-let [invoke (admitted "session.attach")]
                (invoke {"source" (app-source id)})
                (fail! "tool_not_bound" "The attachment service is not bound.")))))
  (let [app-call (fn [operation app opts]
                   (let [id (if (map? app) (get (options app) "view_id") app)]
                     (if-let [invoke (admitted "session.app_operation")]
                       (do (when-not (and (string? id) (seq id))
                             (fail! "invalid_arguments" "Give an app handle or view ID."))
                           (let [opts (if (#{"events" "watch"} operation)
                                        (merge (cond-> {"after" (or (when (map? app) (get (options app) "events_cursor")) 0)}
                                                 (= "watch" operation)
                                                 (assoc "after_seq" (or (when (map? app) (get-in app ["view" "seq"])) 0))) opts)
                                        opts)]
                             (invoke (cond-> {"view_id" id "operation" operation}
                                       (seq opts) (assoc "options" opts)))))
                       (fail! "unavailable" "No live app service is bound."))))]
    (intern 'vis.ui 'events (fn [app & [opts]] (app-call "events" app (options opts))))
    (intern 'vis.ui 'changed (fn [app & [opts]]
                               (let [op (admitted "session.task_operation")
                                     wait (admitted "session.task_wait")]
                                 (tasks/live (app-call "watch" app (options opts)) op wait))))
    (intern 'vis.ui 'patch (fn [app patch] (app-call "patch" app {"patch" (walk/postwalk #(if (map? %) (options %) %) patch)})))
    (intern 'vis.ui 'close (fn [app & [ending]] (app-call "close" app {"ending" (options ending)})))))
