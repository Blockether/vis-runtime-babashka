(ns session-state
  "Pathless bulk transfers and the data-only checkpoint envelope."
  (:require [session-data :as data]
            [session-wire :as wire])
  (:import [java.io BufferedInputStream ByteArrayInputStream InputStream]
           [java.nio.channels Channels SocketChannel]
           [java.security MessageDigest]))

(def codec {"id" "vis-babashka-data" "version" 1})
(def ^:private row-limit (* 1024 1024))
(def ^:private row-factory (wire/strict-factory 64))
(def ^:private max-rows 1024)

(defn- token? [x] (and (string? x) (re-matches #"[0-9a-f]{64}" x)))

(defn- with-bulk! [peer token f]
  (with-open [socket (wire/connect (:path peer))]
    (wire/write! socket (wire/utf8 (str token "\n")))
    (f socket)))

(defn- sha256 [^bytes raw]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest (MessageDigest/getInstance "SHA-256") raw))))

(defn read-blob! [peer {:strs [token bytes sha256] :as ref} limit]
  (when-not (and (= #{"token" "bytes" "sha256"} (set (keys ref))) (token? token)
                 (integer? bytes) (<= 0 bytes limit)
                 (string? sha256) (re-matches #"[0-9a-f]{64}" sha256))
    (wire/fail! "invalid_blob" "Invalid input reference."))
  (with-bulk! peer token
    (fn [socket]
      (let [^InputStream in (Channels/newInputStream socket)
            raw (.readNBytes in (int bytes))]
        (when-not (and (= bytes (alength raw)) (= -1 (.read in)) (= sha256 (session-state/sha256 raw)))
          (wire/fail! "invalid_blob" "Bulk input does not match its length and digest."))
        raw))))

(defn- state-name? [name]
  (and (string? name) (<= 1 (wire/size name) 1024)
       (not (re-find #"[\s,/\[\]{}()\";]" name))))

(defn- excluded [guest bindings]
  (into #{} (keep (fn [[space member]] (when (= (ns-name guest) space) member))) @bindings))

(defn- encoded-row [name v]
  (when (and (state-name? name) (bound? v))
    (try (wire/encode! row-factory {:name name :value (data/encode-value @v 0 (volatile! 100000) false)} row-limit true)
         (catch Exception _ nil))))

(defn capture! [{:keys [guest bindings limits] :as peer} {:strs [token max_bytes] :as sink}]
  (when-not (and (= #{"token" "max_bytes"} (set (keys sink))) (token? token)
                 (integer? max_bytes) (<= 1 max_bytes (get @limits "state_bytes")))
    (wire/fail! "invalid_blob" "Invalid output reference."))
  (let [owned (apply dissoc (ns-interns guest) (excluded guest bindings))]
    (when (> (count owned) max-rows)
      (wire/fail! "state_limit" "Too many checkpoint bindings."))
    (with-bulk! peer token
      (fn [^SocketChannel socket]
        (let [remaining (volatile! max_bytes)
              omissions (reduce (fn [rows [sym v]]
                                  (let [name (str sym)]
                                    (if-let [raw (encoded-row name v)]
                                      (do (when (neg? (vswap! remaining - (alength ^bytes raw)))
                                            (wire/fail! "state_limit" "Checkpoint exceeds its byte limit."))
                                          (wire/write! socket raw)
                                          rows)
                                      (conj rows {:name (wire/clip name 1024) :reason "not_serializable"}))))
                                [] (sort-by (comp str key) owned))]
          (.shutdownOutput socket)
          {:omissions omissions})))))

(defn restore! [{:keys [guest bindings limits] :as peer} source]
  (let [raw (read-blob! peer source (get @limits "state_bytes"))
        reserved (excluded guest bindings)
        checked (with-open [in (BufferedInputStream. (ByteArrayInputStream. raw))]
                  (loop [values {}]
                    (if-let [line (wire/read-line! in row-limit)]
                      (let [{:strs [name value] :as row} (wire/parse! row-factory (wire/decode line))
                            _ (when-not (and (= #{"name" "value"} (set (keys row))) (state-name? name)
                                             (< (count values) max-rows))
                                (wire/fail! "invalid_state" "Invalid checkpoint row."))
                            sym (symbol name)]
                        (when (or (contains? reserved sym) (contains? values sym))
                          (wire/fail! "invalid_state" "Duplicate or reserved checkpoint binding."))
                        (recur (assoc values sym (data/decode-value value 0 (volatile! 100000) false))))
                      values)))]
    (doseq [[sym value] checked] (intern guest sym value))))
