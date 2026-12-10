(ns session-checkpoint
  "The legacy session checkpoint codec for the stand-alone worker."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [session-data :as data]
            [session-eval :as guest-eval]
            [session-transfer :as transfer])
  (:import [java.io BufferedReader ByteArrayOutputStream OutputStream OutputStreamWriter StringReader]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(def ^:private ^:const max-entries 1024)

(def ^:private max-name 256)

(def ^:private max-source 1048576)

(def ^:private ^:const max-base64 16777216)

(def ^:private max-value (* 12 1024 1024))

(defn- fail! [code message] (throw (ex-info message {:code code})))

(defn- invalid! [] (fail! "invalid_state" "Give a valid session checkpoint."))

(defn- value-limit! [] (fail! "value_limit" "A checkpoint value exceeds the byte limit."))

(defn- text-at-most? [x ^long n]
  (and (string? x) (<= (.codePointCount ^String x 0 (.length ^String x)) n)))

(defn- stored-order
  [data]
  (cond (map? data) {"value" (stored-order (get data "value")) "type" (get data "type")}
        (vector? data) (mapv stored-order data)
        :else data))

(defn- serializable [value]
  (try [(data/encode-value value 0 (volatile! 100000) false)]
       (catch Exception _ nil)))

(defn- json-text
  [value ^long limit too-large! options]
  (let [bytes (ByteArrayOutputStream.)
        write! (fn [^bytes raw ^long off ^long len]
                 (when (> (+ (.size bytes) len) limit) (too-large!))
                 (.write bytes raw (int off) (int len)))
        stream (proxy [OutputStream] []
                 (write
                   ([raw] (if (number? raw)
                            (write! (byte-array [(unchecked-byte raw)]) 0 1)
                            (write! raw 0 (alength ^bytes raw))))
                   ([raw off len] (write! raw off len))))]
    (with-open [writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
      (json/generate-stream value writer options))
    (.toString bytes "UTF-8")))

(defn- source-limit! [] (fail! "source_limit" "Checkpoint source exceeds the character limit."))

(defn- source-text
  [forms chunked?]
  (let [source (json-text {"forms" (map #(data/encode-value % 0 (volatile! 100000) true) forms)}
                          transfer/source-limit source-limit! {})]
    (when (and (not chunked?) (not (text-at-most? source max-source))) (source-limit!))
    source))

(defn- value-text
  [data limit]
  ;; The old worker returns JSON data. Vis stores it with value before type,
  ;; slash escapes, and lower-case hex.
  (str/replace (json-text (stored-order data) limit value-limit! {:escape-non-ascii true})
               #"\\\\|\\u[0-9A-F]{4}|/"
               #(if (= % "/") "\\/" (str/lower-case %))))

(defn- utf8 [^String text] (.getBytes text StandardCharsets/UTF_8))

(defn- name-within-limit! [s]
  (when-not (text-at-most? s max-name)
    (fail! "name_limit" "A checkpoint name exceeds the character limit.")))

(defn- count-within-limit! [m]
  (when (> (count m) (long max-entries))
    (fail! "entry_limit" "The checkpoint has too many names.")))

(defn- keep-dependency
  [excluded form]
  (if (= 'declare (first form))
    (let [names (rest form)
          kept (remove excluded names)]
      (when-not (every? symbol? names) (invalid!))
      (cond (= names kept) form
            (seq kept) (with-meta (cons 'declare kept) (meta form))))
    form))

(defn- capture*
  [guest history excluded frame-limit chunked?]
  (let [owned (apply dissoc (ns-interns guest) excluded)
        {:keys [helpers dependencies]} @history
        helpers (filterv (fn [[sym _]] (contains? owned sym)) helpers)
        helper-names (into #{} (map first) helpers)
        remaining (volatile! frame-limit)]
    (count-within-limit! owned)
    (doseq [sym (keys owned)] (name-within-limit! (str sym)))
    (let [source (source-text (concat (keep (partial keep-dependency excluded) dependencies) (map second helpers)) chunked?)
          limit (if chunked? transfer/value-limit max-value)]
      (assoc (reduce-kv (fn [state sym v]
                          (let [id (str sym)]
                            (if (contains? helper-names sym)
                              (assoc-in state [:inventory id] "helper")
                              (let [state (assoc-in state [:inventory id] "value")]
                                (if-let [[data] (serializable @v)]
                                  (let [raw (utf8 (value-text data limit))
                                        n (alength raw)]
                                    (when (> n limit) (value-limit!))
                                    (when (neg? (vswap! remaining - (if chunked? n (* 4 (quot (+ n 2) 3)))))
                                      (fail! "frame_limit" "The checkpoint exceeds the byte limit."))
                                    (assoc-in state [:values id] (if chunked? raw (.encodeToString (Base64/getEncoder) raw))))
                                  (assoc-in state [:omissions id] "not_serializable"))))))
                        {:inventory {} :values {} :omissions {}}
                        owned)
             :source (if chunked? (utf8 source) source)))))

(defn capture [guest history excluded frame-limit]
  (capture* guest history excluded frame-limit false))

(defn capture-bundle [guest history excluded]
  (transfer/bundle (capture* guest history excluded transfer/total-limit true)))

(defn- parse-one
  [text]
  (let [[value :as items] (take 2 (json/parsed-seq (StringReader. text)))]
    (when-not (= 1 (count items)) (invalid!))
    value))

(defn- decode-bytes
  [s]
  (when-not (string? s) (invalid!))
  (when (> (count s) (long max-base64)) (value-limit!))
  (let [raw (.decode (Base64/getDecoder) ^String s)]
    (when-not (= s (.encodeToString (Base64/getEncoder) raw)) (invalid!))
    (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap raw)))))

(defn- value-name
  [s]
  (name-within-limit! s)
  (let [sym (symbol s)]
    (when (or (str/blank? s) (namespace sym)) (invalid!))
    sym))

(defn- restore-forms
  [source excluded chunked?]
  (if (nil? source)
    []
    (do (when-not (string? source) (invalid!))
        (when (and (not chunked?) (not (text-at-most? source max-source))) (source-limit!))
        (let [body (parse-one source)]
          (when-not (and (map? body) (= #{"forms"} (set (keys body))) (vector? (get body "forms")))
            (invalid!))
          (into []
                (keep (fn [data]
                        (let [form (data/decode-value data 0 (volatile! 100000))
                              [head sym] (when (seq? form) form)]
                          (cond
                            (guest-eval/helper-op? head) (do (when-not (and (symbol? sym) (not (namespace sym)))
                                                               (invalid!))
                                                             (when-not (contains? excluded sym) form))
                            (guest-eval/dependency-op? head) (keep-dependency excluded form)
                            :else (invalid!)))))
                (get body "forms"))))))

(defn prepare-restore
  "Check and decode the complete request before changing any guest state."
  ([source values excluded] (prepare-restore source values excluded false))
  ([source values excluded chunked?]
   (try (when-not (map? values) (invalid!))
        (count-within-limit! values)
        {:bindings (into [] (keep (fn [[s data]]
                                    (let [sym (value-name s)
                                          value (data/decode-value (parse-one (if chunked? (transfer/utf8 data) (decode-bytes data)))
                                                              0 (volatile! 100000))]
                                      (when-not (contains? excluded sym) [sym value])))) values)
         :forms (restore-forms source excluded chunked?)}
        (catch Exception e
          (if (:code (ex-data e)) (throw e) (invalid!))))))

(defn restore!
  "Replay checked state in the legacy order. A replay error requires a fresh worker."
  [guest history {:keys [bindings forms]}]
  (doseq [[sym value] bindings] (intern guest sym value))
  (binding [*ns* guest *in* (BufferedReader. (StringReader. "")) *read-eval* false]
    (doseq [form forms] (guest-eval/eval-form guest history form))))
