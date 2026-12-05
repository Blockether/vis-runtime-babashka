(ns vis.internal.media-source
  "The shared path and bytes conversion for UI media."
  (:require [clojure.string :as str]
            [vis.internal.context :as context]
            [vis.internal.view-schema :as schema]))

(defn source [value]
  (if (string? value) {"path" value} {"data" value}))

(defn request [kind fields]
  (update-keys (context/call! :ui-media [kind fields]) schema/field-key))

(defn fields [operation value kind media-type]
  (let [pattern (schema/source-rule operation "url_pattern")
        source (if (and (string? value) pattern (re-find (re-pattern pattern) value))
                 {"url" value}
                 (source value))]
    (request operation (cond-> source
                         kind (assoc "kind" (name kind))
                         media-type (assoc "media_type" media-type)))))

(defn check-alt! [alt component]
  (let [{minimum "minLength" maximum "maxLength" message "x-vis-source-text"}
        (get (schema/component-fields component) "alt")]
    (when-not (and (string? alt) (not (str/blank? alt))
                   (<= minimum (count (re-seq #"(?s)." alt)) maximum))
      (throw (ex-info (-> message
                          (str/replace "{min}" (str minimum))
                          (str/replace "{max}" (str maximum))) {})))))
