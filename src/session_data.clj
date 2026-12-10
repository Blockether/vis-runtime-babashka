(ns session-data
  "The tagged values shared by both session checkpoint codecs."
  (:import [java.util.regex Pattern]))

(defn- invalid! []
  (throw (ex-info "Give a valid session checkpoint." {:code "invalid_state"})))

;; Keep these tags and their order equal to the shipped worker's codec.
(defn- tagged [tag payload] {"type" tag "value" payload})

(defn encode-value
  [value ^long depth remaining form?]
  (when (or (> depth 64) (neg? (long (vswap! remaining #(dec (long %))))))
    (throw (ex-info "Checkpoint value exceeds its limits." {})))
  (let [encode #(encode-value % (inc depth) remaining form?)]
    (if-some [m (meta value)]
      (tagged "metadata" [(encode (with-meta value nil)) (encode m)])
      (cond (or (nil? value) (boolean? value) (string? value)) value
            (instance? clojure.lang.BigInt value) (tagged "bigint" (str value))
            (and (integer? value) (<= -9007199254740991 value 9007199254740991)) value
            (integer? value) (tagged "integer" (str value))
            (ratio? value) (tagged "ratio" [(str (numerator value)) (str (denominator value))])
            (decimal? value) (tagged "decimal" (str value))
            (and (float? value) (or form? (Double/isFinite (double value)))) (tagged "float" (str value))
            (keyword? value) (tagged "keyword" (subs (str value) 1))
            (symbol? value) (tagged "symbol" (str value))
            (char? value) (tagged "character" (str value))
            (uuid? value) (tagged "uuid" (str value))
            (inst? value) (tagged "instant" (str (inst-ms value)))
            (record? value) (throw (ex-info "Checkpoint records are not supported." {}))
            (map? value) (tagged "map" (mapv (fn [[k v]] [(encode k) (encode v)]) value))
            (vector? value) (mapv encode value)
            (or (list? value) (and form? (seq? value))) (tagged "list" (mapv encode value))
            (and form? (instance? Pattern value)) (tagged "pattern" [(.pattern ^Pattern value) (.flags ^Pattern value)])
            (set? value) (tagged "set" (mapv encode value))
            :else (throw (ex-info "Checkpoint value is not supported." {}))))))

(defn- pair? [x] (and (vector? x) (= 2 (count x))))

(defn- decode-tagged
  [tag payload decode form?]
  (when (and (= "pattern" tag) (not form?)) (invalid!))
  (when-not (case tag
              ("bigint" "integer" "decimal" "float" "keyword" "symbol" "uuid" "instant") (string? payload)
              "character" (and (string? payload) (= 1 (count payload)))
              "ratio" (and (pair? payload) (every? string? payload))
              "map" (and (vector? payload) (every? pair? payload))
              ("list" "set") (vector? payload)
              "pattern" (and (pair? payload) (string? (first payload)) (integer? (second payload)))
              "metadata" (pair? payload)
              false)
    (invalid!))
  (case tag
    "bigint" (bigint payload)
    "integer" (Long/parseLong payload)
    "ratio" (let [[n d] payload] (apply / [(bigint n) (bigint d)]))
    "decimal" (bigdec payload)
    "float" (Double/parseDouble payload)
    "keyword" (keyword payload)
    "symbol" (symbol payload)
    "character" (first payload)
    "uuid" (or (parse-uuid payload) (invalid!))
    "instant" (java.util.Date. (Long/parseLong payload))
    "map" (into {} (map (fn [[k v]] [(decode k) (decode v)])) payload)
    "list" (apply list (map decode payload))
    "pattern" (let [[pattern flags] payload] (Pattern/compile pattern (int flags)))
    "set" (into #{} (map decode) payload)
    "metadata" (let [[value m] payload
                     metadata (decode m)]
                 (when-not (map? metadata) (invalid!))
                 (with-meta (decode value) metadata))))

(defn decode-value
  ([data depth remaining] (decode-value data depth remaining true))
  ([data ^long depth remaining form?]
   (when (or (> depth 64) (neg? (long (vswap! remaining #(dec (long %))))))
     (throw (ex-info "Checkpoint value exceeds its limits." {})))
   (let [decode #(decode-value % (inc depth) remaining form?)]
     (cond (vector? data) (mapv decode data)
           (map? data) (do (when-not (= #{"type" "value"} (set (keys data))) (invalid!))
                           (decode-tagged (get data "type") (get data "value") decode form?))
           (or (nil? data) (boolean? data) (string? data)
               (and (integer? data) (<= -9007199254740991 data 9007199254740991))) data
           :else (invalid!)))))
