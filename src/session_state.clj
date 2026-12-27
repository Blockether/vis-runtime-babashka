(ns session-state
  "Pathless bulk transfers for values and helper definitions."
  (:require [session-data :as data]
            [session-eval :as guest-eval]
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

(defn- kept-definitions
  "The inert definitions of this session, in the order they were written.
   A bound tool and a var that is gone keep no row."
  [guest bindings definitions]
  (let [owned (ns-interns guest)
        reserved (excluded guest bindings)]
    (filterv (fn [{:keys [name function]}]
               (and (not (and name (contains? reserved name)))
                    (or (nil? name)
                        (when-let [v (get owned name)]
                          (and (bound? v) (identical? @v function))))))
             @definitions)))

(defn- encoded-definition [{:keys [name source]}]
  (when (and (or (nil? name) (state-name? (str name)))
             (string? source) (<= 1 (wire/size source) row-limit))
    (try (wire/encode! row-factory {:name (some-> name str) :definition source} row-limit true)
         (catch Exception _ nil))))

(defn capture! [{:keys [guest bindings limits definitions] :as peer} id {:strs [max_bytes] :as sink}]
  (when-not (and (= #{"max_bytes"} (set (keys sink)))
                 (integer? max_bytes) (<= 1 max_bytes (get @limits "state_bytes")))
    (wire/fail! "invalid_blob" "Invalid output reference."))
  (let [owned (apply dissoc (ns-interns guest) (excluded guest bindings))
        definitions (kept-definitions guest bindings definitions)
        rows (mapv (fn [{:keys [name] :as entry}] [(some-> name str) (encoded-definition entry)]) definitions)]
    (when (> (+ (count owned) (count (remove :name definitions))) max-rows)
      (wire/fail! "state_limit" "Too many checkpoint bindings."))
    (let [remaining (volatile! max_bytes)
          write! (fn [raw]
                   (when (neg? (vswap! remaining - (alength ^bytes raw)))
                     (wire/fail! "state_limit" "Checkpoint exceeds its byte limit."))
                   (wire/send-bulk! peer id raw))
          restored (into #{} (keep (fn [[name raw]] (when raw name))) rows)
          omissions (reduce (fn [rows [sym v]]
                              (let [name (str sym)]
                                (if-let [raw (encoded-row name v)]
                                  (do (write! raw) rows)
                                  (if (contains? restored name)
                                    rows
                                    (conj rows {:name (wire/clip name 1024) :reason "not_serializable"})))))
                            [] (sort-by (comp str key) owned))]
      (doseq [[_ raw] rows :when raw] (write! raw))
      (write! (byte-array 0))
      {:omissions omissions})))

(defn- read-rows
  "Split the checkpoint into binding values and inert definitions, in order."
  [raw]
  (with-open [in (BufferedInputStream. (ByteArrayInputStream. raw))]
    (loop [values {} definitions [] rows 0]
      (if-let [line (wire/read-line! in row-limit)]
        (let [{:strs [name value definition] :as row} (wire/parse! row-factory (wire/decode line))
              keys (set (keys row))]
          (when (>= rows max-rows)
            (wire/fail! "invalid_state" "Too many checkpoint rows."))
          (cond
            (= #{"name" "value"} keys)
            (do (when-not (state-name? name)
                  (wire/fail! "invalid_state" "Invalid checkpoint row."))
                (let [sym (symbol name)]
                  (when (contains? values sym)
                    (wire/fail! "invalid_state" "Duplicate checkpoint binding."))
                  (recur (assoc values sym (data/decode-value value 0 (volatile! 100000) false))
                         definitions (inc rows))))

            (and (= #{"name" "definition"} keys)
                 (or (nil? name) (state-name? name))
                 (string? definition) (<= 1 (wire/size definition) row-limit))
            (recur values
                   (conj definitions {:name (some-> name symbol) :source definition})
                   (inc rows))

            :else (wire/fail! "invalid_state" "Invalid checkpoint row.")))
        [values definitions]))))

(defn- replay!
  "Validate one whole row before evaluating it. Missing dependencies affect only that helper."
  [guest {:keys [source name] :as entry}]
  (try
    (let [forms (volatile! [])]
      (guest-eval/read-block guest source #(vswap! forms conj %))
      (when (= 1 (count @forms))
        (let [form (first @forms)
              checked (guest-eval/definition form source)]
          (when (and checked (= name (:name checked)))
            ;; An own file name, so an error names this helper and not another one.
            (binding [*ns* guest *file* (str "<restored " (or name source) ">")]
              (let [value (eval form)]
                (if name (assoc entry :function @value) entry)))))))
    (catch Throwable _ nil)))

(defn restore! [{:keys [guest bindings definitions]} stream]
  (let [raw (read-blob! stream)
        reserved (excluded guest bindings)
        [values entries] (read-rows raw)
        _ (doseq [[sym value] values :when (not (contains? reserved sym))] (intern guest sym value))
        kept (into [] (keep #(replay! guest %))
                   (remove (fn [{:keys [name]}] (and name (or (contains? reserved name) (contains? values name)))) entries))]
    (reset! definitions kept)
    {}))
