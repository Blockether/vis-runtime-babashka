(ns session-migration
  "Convert a compiled-adapter revision without evaluating its forms."
  (:require [clojure.set :as set]
            [legacy-blake2b :as blake2b]
            [session-checkpoint :as checkpoint]
            [session-eval :as guest-eval]
            [session-transfer :as transfer])
  (:import [java.io ByteArrayInputStream]
           [java.util.zip ZipInputStream]))

(def ^:private legacy-format
  {"runtime_id" "babashka" "format_id" "vis-babashka-json" "format_version" 1})

(defn- unknown! []
  (throw (ex-info "Unrecognized legacy checkpoint artifact." {:code "unknown_state_artifact"})))

(defn- legacy-files [^bytes raw]
  ;; The host lists the revision files in name order, not manifest order.
  (let [directory (transfer/directory-names raw)]
    (with-open [zip (ZipInputStream. (ByteArrayInputStream. raw))]
      (loop [files {} room (+ (long transfer/total-limit) (long transfer/source-limit) (long transfer/manifest-limit))]
        (if-let [entry (.getNextEntry zip)]
          (let [name (.getName entry)
                limit (long (case name
                              "manifest.json" transfer/manifest-limit
                              "helpers.clj" transfer/source-limit
                              (if (re-matches #"(?:[0-9a-f]{32}|[0-9a-f]{64})\.bin" name)
                                transfer/value-limit
                                (unknown!))))]
            (when (or (contains? files name) (not (contains? directory name))) (unknown!))
            (let [data (.readNBytes zip (inc (int (min limit room))))
                  n (alength data)]
              (when (> n (min limit room)) (transfer/invalid!))
              (recur (assoc files name data) (- room n))))
          (do (when-not (= directory (set (keys files))) (unknown!))
              files))))))

(defn- artifact-row? [row limit]
  (let [{:strs [size digest]} row]
    (and (map? row) (integer? size) (<= 0 size limit)
         (string? digest) (re-matches #"[0-9a-f]{32}|[0-9a-f]{64}" digest))))

(defn- verify! [^bytes raw {:strs [size digest]}]
  (when-not raw (unknown!))
  (when-not (= size (alength raw)) (transfer/invalid!))
  (let [actual (if (= (count digest) 32)
                 (transfer/hex (blake2b/digest raw))
                 (get (transfer/seal raw) "digest"))]
    (when-not (= actual digest) (transfer/invalid!)))
  raw)

(defn- value-files [values]
  (reduce (fn [files {:strs [digest] :as row}]
            (let [file (str digest ".bin")]
              (when (and (contains? files file) (not= row (get files file))) (transfer/invalid!))
              (assoc files file row)))
          {} (vals values)))

(defn- valid-inventory? [inventory omissions values]
  (and (transfer/names? inventory 256) (transfer/names? omissions 4096)
       (every? #{"helper" "value"} (vals inventory))
       (let [kept (set (keys values)) missing (set (keys omissions))]
         (and (empty? (set/intersection kept missing))
              (= (set/union kept missing)
                 (into #{} (keep (fn [[name kind]] (when (= kind "value") name))) inventory))))))

(defn- convert! [from raw]
  (let [files (legacy-files raw)
        manifest (or (get files "manifest.json") (unknown!))
        {:strs [revision source values inventory omissions] :as body} (transfer/manifest-object manifest)]
    (when-not (and (= from (select-keys body (keys legacy-format)))
                   (= (set (keys body)) (into #{"source" "values" "inventory" "omissions" "revision"} (keys legacy-format)))
                   (string? revision) (re-matches #"[0-9a-f-]{36}" revision)
                   (= "helpers.clj" (get source "path"))
                   (= "utf-8" (get source "encoding")))
      (unknown!))
    (when-not (and (artifact-row? source transfer/source-limit)
                   (= #{"path" "size" "digest" "encoding"} (set (keys source)))
                   (map? values) (<= (count values) 1024)
                   (every? #(and (artifact-row? % transfer/value-limit)
                                 (= #{"size" "digest"} (set (keys %)))) (vals values))
                   (<= (reduce + 0 (map #(get % "size") (vals values))) transfer/total-limit)
                   (valid-inventory? inventory omissions values))
      (transfer/invalid!))
    (let [expected (assoc (value-files values) "helpers.clj" source)]
      (when-not (= (conj (set (keys expected)) "manifest.json") (set (keys files))) (unknown!))
      (doseq [[file row] expected] (verify! (get files file) row))
      (let [source (get files "helpers.clj")
            values (update-vals values #(get files (str (get % "digest") ".bin")))]
        (let [{:keys [forms]} (checkpoint/prepare-restore (transfer/utf8 source) values #{} true)
              helpers (into #{} (keep (fn [[op name]] (when (guest-eval/helper-op? op) (str name)))) forms)]
          (when-not (= helpers (into #{} (keep (fn [[name kind]] (when (= kind "helper") name))) inventory))
            (transfer/invalid!)))
        (transfer/bundle {:source source :values values :inventory inventory :omissions omissions})))))

(defn migrate [from raw]
  (when-not (= legacy-format from)
    (throw (ex-info "This legacy checkpoint format is not supported." {:code "unsupported_state_format"})))
  (convert! from raw))
