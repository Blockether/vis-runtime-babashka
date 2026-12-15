(ns vis.internal.session-paths
  "Home expansion for the file functions that a session's blocks call."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Path]))

(def ^:dynamic *home*
  "A home directory that replaces the environment. Tests bind a temporary path."
  nil)

(defn home
  "The home directory of the worker process.
   Babashka keeps the home of the machine that built it in user.home, so the
   environment wins over that property."
  []
  (or *home*
      (System/getenv "HOME")
      (System/getenv "USERPROFILE")
      (System/getProperty "user.home")))

(defn expand
  "Expand a leading ~ or ~/ to the home directory. Return every other value as it is."
  [path]
  (cond
    (instance? File path)
    (let [raw (.getPath ^File path) expanded (expand raw)]
      (if (= raw expanded) path (File. expanded)))

    (instance? Path path)
    (let [raw (str path) expanded (expand raw)]
      (if (= raw expanded) path (.toPath (File. expanded))))

    (not (string? path)) path
    (= "~" path) (home)
    (str/starts-with? path "~/") (str (home) (subs path 1))
    :else path))

(defn- via-path
  "Return `f` with its first argument, a path, expanded."
  [f]
  (fn [path & args] (apply f (expand path) args)))

(defn install!
  "Expand a leading ~ in the paths that the guest file functions receive."
  []
  (doseq [[var f] {#'clojure.core/slurp (via-path slurp)
                   #'clojure.core/spit (via-path spit)
                   #'io/reader (via-path io/reader)
                   #'io/writer (via-path io/writer)
                   #'io/input-stream (via-path io/input-stream)
                   #'io/output-stream (via-path io/output-stream)
                   #'io/file (via-path io/file)}]
    (alter-var-root var (constantly f))))
