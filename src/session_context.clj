(ns session-context
  "The session snapshot a runtime binds as vis/ctx, and the grants of its access map."
  (:require [clojure.string :as str]
            [session-wire :as wire]))

(defn- fail! [message] (wire/fail! "invalid_context" message))

(defn- object! [value what]
  (when-not (map? value) (fail! (str "Give " what " as an object.")))
  value)

(defn- absolute? [^String path]
  (or (str/starts-with? path "/")
      (str/starts-with? path "\\\\")
      (boolean (re-matches #"(?i)[a-z]:[\\/].*" path))))

(defn roots
  "Project explicit filesystem grants before configure changes any bindings.
   The gateway validates the rest of the snapshot."
  [context]
  (let [entries (object! (get context "filesystem" {}) "the filesystem map")
        access (object! (get context "access" {}) "the access map")
        grants (object! (get access "filesystem" {}) "the filesystem grants")]
    (reduce-kv
      (fn [paths id mode]
        (when-not (and (string? id) (not (str/blank? id)))
          (fail! "Give each filesystem grant a nonblank ID."))
        (when-not (#{"read-only" "read-write"} mode)
          (fail! (str "Give " id " the read-only or read-write mode.")))
        (let [path (get-in entries [id "path"])]
          (when-not (and (string? path) (absolute? path) (not (str/includes? path "\u0000")))
            (fail! (str "Give the granted filesystem entry " id " an absolute path.")))
          (assoc paths id path)))
      {} grants)))
