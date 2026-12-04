(ns session-views
  "Load local view builders and project the admitted attachment services."
  (:require [clojure.java.io :as io]
            [clojure.walk :as walk])
  (:import [java.nio.file Path]
           [java.util Base64]))

(def ^:private ui-source
  (delay
    (let [resource (or (io/resource "session_ui.bb")
                       (throw (ex-info "The package has no session view SDK." {})))]
      (load-file (.getAbsolutePath (io/file resource)))
      (ns-resolve 'session-ui-port '*request-media*))))

(defn load-ui! [] @ui-source)

(defn with-media-port
  "Bind the active eval's media port. The host at UPSTREAM offers no media door."
  [fail! run]
  (with-bindings {@ui-source (fn [_operation _payload]
                               (fail! "unavailable" "No UI media service is bound."))}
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
    "session.get_attachment" (reader invoke options identity)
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
  (doseq [member '[events changed patch close]]
    (intern 'vis.ui member (fn [& _] (fail! "unavailable" "No live app service is bound.")))))
