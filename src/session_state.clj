(ns session-state
  "Pathless bulk transfers and the data-only checkpoint envelope."
  (:require [session-data :as data]
            [session-wire :as wire])
  (:import [java.io BufferedInputStream ByteArrayInputStream ByteArrayOutputStream]
           [java.security MessageDigest]))

(def codec {"id" "vis-babashka-data" "version" 1})
(def ^:private row-limit (* 1024 1024))
(def ^:private row-factory (wire/strict-factory 64))
(def ^:private max-rows 1024)

(defn sha256 [^bytes raw]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest (MessageDigest/getInstance "SHA-256") raw))))

(defn open-input! [{:keys [input]} id {:strs [bytes sha256] :as ref} limit]
  (when-not (and (= #{"bytes" "sha256"} (set (keys ref))) (integer? bytes) (<= 0 bytes limit)
                 (string? sha256) (re-matches #"[0-9a-f]{64}" sha256) (nil? @input))
    (wire/fail! "invalid_blob" "Invalid input reference."))
  (let [stream {:id id :size bytes :digest sha256 :data (ByteArrayOutputStream.) :sealed (promise)}]
    (reset! input stream)
    stream))

(defn route-chunk! [{:keys [input]} [id ^bytes raw]]
  (let [{stream-id :id :keys [size ^ByteArrayOutputStream data sealed]} @input
        n (alength raw)]
    (when-not (and (= id stream-id) (<= (+ (.size data) n) size))
      (wire/fail! "invalid_frame" "Bulk chunk exceeds or has no open stream."))
    (if (zero? n)
      (let [stream @input]
        (reset! input nil)
        (deliver sealed (.toByteArray data))
        stream)
      (do (.write data raw 0 n) nil))))

(defn read-blob! [{:keys [sealed size digest]}]
  (let [^bytes raw @sealed]
    (when-not (and (= size (alength raw)) (= digest (sha256 raw)))
      (wire/fail! "invalid_blob" "Bulk input does not match its length and digest."))
    raw))

(defn- state-name? [name]
  (and (string? name) (<= 1 (wire/size name) 1024)
       (not (re-find #"[\s,/\[\]{}()\";]" name))))

(defn- excluded [guest bindings]
  (into #{} (keep (fn [[space member]] (when (= (ns-name guest) space) member))) @bindings))

(defn- encoded-row [name v]
  (when (and (state-name? name) (bound? v))
    (try (wire/encode! row-factory {:name name :value (data/encode-value @v 0 (volatile! 100000) false)} row-limit true)
         (catch Exception _ nil))))

(defn capture! [{:keys [guest bindings limits] :as peer} id {:strs [max_bytes] :as sink}]
  (when-not (and (= #{"max_bytes"} (set (keys sink)))
                 (integer? max_bytes) (<= 1 max_bytes (get @limits "state_bytes")))
    (wire/fail! "invalid_blob" "Invalid output reference."))
  (let [owned (apply dissoc (ns-interns guest) (excluded guest bindings))]
    (when (> (count owned) max-rows)
      (wire/fail! "state_limit" "Too many checkpoint bindings."))
    (let [remaining (volatile! max_bytes)
          omissions (reduce (fn [rows [sym v]]
                              (let [name (str sym)]
                                (if-let [raw (encoded-row name v)]
                                  (do (when (neg? (vswap! remaining - (alength ^bytes raw)))
                                        (wire/fail! "state_limit" "Checkpoint exceeds its byte limit."))
                                      (wire/send-bulk! peer id raw)
                                      rows)
                                  (conj rows {:name (wire/clip name 1024) :reason "not_serializable"}))))
                            [] (sort-by (comp str key) owned))]
      (wire/send-bulk! peer id (byte-array 0))
      {:omissions omissions})))

(defn restore! [{:keys [guest bindings]} stream]
  (let [raw (read-blob! stream)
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
