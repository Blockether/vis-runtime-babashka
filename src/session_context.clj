(ns session-context
  "The session snapshot a runtime binds as vis/ctx, and the grants of its access map."
  (:require [clojure.string :as str]
            [session-wire :as wire]))

(def ^:private domains
  "The closed set of top-level snapshot keys."
  #{"session" "scope" "agent" "environment" "project" "filesystem" "access" "budget"
    "shells" "apps" "council" "goal" "extensions" "symbols" "cwd" "omitted_images"})

(def ^:private session-keys
  "The session facts: the ID, the filesystem entry of the root, and the runtime name."
  #{"id" "root" "runtime"})

(def ^:private root-keys
  "The fields of one filesystem entry. The mode lives in the access map."
  #{"path" "description" "source"})

(def ^:private modes
  "The modes the access map gives a filesystem entry."
  #{"read-only" "read-write"})

(defn- fail! [message] (wire/fail! "invalid_context" message))

(defn- object! [value what]
  (when-not (map? value) (fail! (str "Give " what " as an object.")))
  value)

(defn- text! [value what]
  (when-not (and (string? value) (not (str/blank? value)))
    (fail! (str "Give " what " text that is not blank.")))
  value)

(defn- absolute? [^String path]
  (or (str/starts-with? path "/")
      (str/starts-with? path "\\\\")
      (boolean (re-matches #"(?i)[a-z]:[\\/].*" path))))

(defn- checked-root [id entry]
  (text! id "the filesystem ID")
  (object! entry (str "the filesystem entry " id))
  (doseq [key (keys entry) :when (not (contains? root-keys key))]
    (fail! (str "The filesystem entry " id " has no " key " field.")))
  (let [path (get entry "path")]
    (when-not (and (string? path) (absolute? path))
      (fail! (str "Give the filesystem entry " id " an absolute path.")))
    (doseq [key ["description" "source"] :when (contains? entry key)]
      (text! (get entry key) (str "the " key " of the filesystem entry " id)))
    path))

(defn- checked-roots
  "The path of every filesystem entry. Two entries never name one path."
  [filesystem]
  (object! filesystem "the filesystem map")
  (let [paths (reduce-kv (fn [out id entry] (assoc out id (checked-root id entry))) {} filesystem)]
    (reduce-kv (fn [seen id path]
                 (when-let [other (get seen path)]
                   (fail! (str "The filesystem entries " other " and " id " share the path " path ".")))
                 (assoc seen path id))
               {} paths)
    paths))

(defn- checked-grants
  "The mode of every granted filesystem entry. A grant names an entry that exists."
  [access filesystem]
  (object! access "the access map")
  (let [grants (get access "filesystem")]
    (cond
      (nil? grants) {}
      (not (map? grants)) (fail! "Give the filesystem grants as an object keyed by a filesystem ID.")
      :else (reduce-kv (fn [out id mode]
                         (text! id "the granted filesystem ID")
                         (when-not (contains? modes mode)
                           (fail! (str "Give the granted filesystem entry " id " the read-only or read-write mode.")))
                         (when-not (contains? filesystem id)
                           (fail! (str "The access map grants " id ", which has no filesystem entry.")))
                         (assoc out id mode))
                       {} grants))))

(defn- checked-session
  "The session facts. The root names one filesystem entry."
  [session filesystem]
  (object! session "the session")
  (doseq [key (keys session) :when (not (contains? session-keys key))]
    (fail! (str "The session has no " key " field.")))
  (text! (get session "id") "the session ID")
  (doseq [key ["root" "runtime"] :when (contains? session key)]
    (text! (get session key) (str "the session " key)))
  (when-let [root (get session "root")]
    (when-not (contains? filesystem root)
      (fail! (str "The session root " root " names no filesystem entry.")))))

(defn validate!
  "Check a whole snapshot before it replaces vis/ctx, and return it unchanged.
   A missing filesystem map grants nothing. An entry alone is never a grant."
  [context]
  (object! context "the session context")
  (doseq [key (keys context) :when (not (contains? domains key))]
    (fail! (str "The session context has no " key " field.")))
  (doseq [[key value] context :when (not= "cwd" key)]
    (object! value (str "the session " key)))
  (when (contains? context "cwd") (text! (get context "cwd") "the working directory"))
  (let [filesystem (if (contains? context "filesystem") (checked-roots (get context "filesystem")) {})]
    (when (contains? context "access") (checked-grants (get context "access") filesystem))
    (when (contains? context "session") (checked-session (get context "session") filesystem))
    context))

(defn roots
  "Map each granted filesystem ID to its path. A filesystem entry alone stays out."
  [context]
  (let [entries (get context "filesystem")
        grants (get-in context ["access" "filesystem"])]
    (reduce-kv (fn [paths id _] (assoc paths id (get-in entries [id "path"]))) {} (or grants {}))))
