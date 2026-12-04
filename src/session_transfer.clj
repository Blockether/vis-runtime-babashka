(ns session-transfer
  "Bounded, sealed byte transfers for session source and checkpoints."
  (:require [cheshire.core :as json])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream StringReader]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util Arrays Base64]
           [java.util.zip ZipEntry ZipInputStream ZipOutputStream]))

(def source-limit (* 4 1024 1024))

(def value-limit (* 16 1024 1024))

(def total-limit (* 128 1024 1024))

(def transfer-limit (* 256 1024 1024))

(def ^:private chunk-limit (* 768 1024))

(def manifest-limit (* 8 1024 1024))

(def ^:private directory-limit (* 1024 1024))

(defn invalid! [] (throw (ex-info "Give a valid sealed transfer." {:code "invalid_state"})))

(defn utf8 [^bytes raw]
  (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap raw))))

(defn hex [raw]
  (apply str (map #(format "%02x" (bit-and % 255)) raw)))

(defn- digest [^bytes raw]
  (hex (.digest (MessageDigest/getInstance "SHA-256") raw)))

(defn seal [^bytes raw] {"size" (alength raw) "digest" (digest raw)})

(defn take-upload! [upload expected limit]
  (let [[^ByteArrayOutputStream in] (reset-vals! upload nil)]
    (when-not (and in (map? expected) (= #{"size" "digest"} (set (keys expected)))
                   (= (.size in) (get expected "size")) (<= 1 (.size in) limit))
      (invalid!))
    (let [raw (.toByteArray in)]
      (when-not (= expected (seal raw)) (invalid!))
      raw)))

(defn chunk! [upload download {:strs [action offset data size] :as request}]
  (when-not (and (integer? offset) (<= 0 offset (dec transfer-limit))) (invalid!))
  (case action
    "write"
    (let [^ByteArrayOutputStream out (or @upload (ByteArrayOutputStream.))]
      (when-not (and (= #{"id" "op" "action" "offset" "data"} (set (keys request)))
                     (= offset (.size out)) (string? data) (<= 4 (count data) 1048576))
        (invalid!))
      (let [raw (.decode (Base64/getDecoder) ^String data)
            n (alength raw)]
        (when-not (and (<= 1 n chunk-limit) (<= (+ offset n) transfer-limit)
                       (= data (.encodeToString (Base64/getEncoder) raw)))
          (invalid!))
        (.write out raw 0 n)
        (reset! upload out)
        nil))
    "read"
    (let [^bytes raw @download]
      (when-not (and (= #{"id" "op" "action" "offset" "size"} (set (keys request)))
                     raw (integer? size) (<= 1 size chunk-limit) (<= (+ offset size) (alength raw)))
        (invalid!))
      (let [end (+ offset size)
            data (.encodeToString (Base64/getEncoder) (Arrays/copyOfRange raw (int offset) (int end)))]
        (when (= end (alength raw)) (reset! download nil))
        {:offset offset :data data}))
    (invalid!)))

(defn- put! [^ZipOutputStream zip ^String name ^bytes raw]
  (.putNextEntry zip (ZipEntry. name))
  (.write zip raw)
  (.closeEntry zip))

(defn bundle [{:keys [source values inventory omissions]}]
  (let [source-file "helpers.txt"
        source-meta (assoc (seal source) "path" source-file "encoding" "utf-8")
        values-meta (update-vals values seal)
        files (into (sorted-map) (map (fn [[id row]] [(str (get row "digest") ".bin") (get values id)])) values-meta)
        manifest (json/generate-string {"source" source-meta "values" values-meta "inventory" inventory "omissions" omissions})
        raw (.getBytes ^String manifest StandardCharsets/UTF_8)
        out (ByteArrayOutputStream.)]
    (when (> (alength raw) manifest-limit) (invalid!))
    (with-open [zip (ZipOutputStream. out)]
      (put! zip "manifest.json" raw)
      (put! zip source-file source)
      (doseq [[name data] files] (put! zip name data)))
    (.toByteArray out)))

(defn- directory [^bytes raw]
  (let [end (- (alength raw) 22)]
    (when (neg? end) (invalid!))
    (let [buffer (doto (.slice (ByteBuffer/wrap raw end 22)) (.order ByteOrder/LITTLE_ENDIAN))
          n (.getShort buffer 10)
          size (.getInt buffer 12)
          start (.getInt buffer 16)]
      (when-not (and (= 0x06054b50 (.getInt buffer 0))
                     (zero? (.getInt buffer 4)) (= n (.getShort buffer 8))
                     (<= 2 n 1026) (<= (* 46 n) size directory-limit)
                     (pos? start) (= end (+ start size)) (zero? (.getShort buffer 20)))
        (invalid!))
      [n start end])))

(defn directory-names [^bytes raw]
  (let [[n start end] (directory raw)
        end (long end)
        buffer (doto (ByteBuffer/wrap raw) (.order ByteOrder/LITTLE_ENDIAN))]
    (loop [left (long n) offset (long start) names #{}]
      (if (zero? left)
        (if (= offset end) names (invalid!))
        (do (when (or (> (+ offset 46) end) (not= 0x02014b50 (.getInt buffer offset))) (invalid!))
            (let [name-size (bit-and 0xffff (.getShort buffer (+ offset 28)))
                  extra-size (bit-and 0xffff (.getShort buffer (+ offset 30)))
                  comment-size (bit-and 0xffff (.getShort buffer (+ offset 32)))
                  name-start (+ offset 46)
                  next (+ name-start name-size extra-size comment-size)]
              (when (or (> next end) (zero? name-size)) (invalid!))
              (let [name (utf8 (Arrays/copyOfRange raw (int name-start) (int (+ name-start name-size))))]
                (when (contains? names name) (invalid!))
                (recur (dec left) next (conj names name)))))))))

(defn- entry! [^ZipInputStream zip name]
  (when-not (= name (some-> (.getNextEntry zip) .getName)) (invalid!)))

(defn- row? [row limit]
  (and (map? row) (integer? (get row "size")) (<= 0 (get row "size") limit)
       (string? (get row "digest")) (re-matches #"[0-9a-f]{64}" (get row "digest"))))

(defn- artifact! [^ZipInputStream zip {:strs [size] checksum "digest"}]
  (let [raw (.readNBytes zip (inc (int size)))]
    (when-not (and (= size (alength raw)) (= checksum (digest raw))) (invalid!))
    raw))

(defn manifest-object [raw]
  (let [[value :as items] (take 2 (json/parsed-seq (StringReader. (utf8 raw))))]
    (when-not (and (= 1 (count items)) (map? value)) (invalid!))
    value))

(defn names? [rows max-length]
  (and (map? rows) (<= (count rows) 1024)
       (every? (fn [[k v]]
                 (and (<= (count k) 256) (string? v) (not (empty? v)) (<= (count v) max-length))) rows)))

(defn unbundle [^bytes raw]
  (let [[entries] (directory raw)]
    (with-open [zip (ZipInputStream. (ByteArrayInputStream. raw))]
      (entry! zip "manifest.json")
      (let [manifest (.readNBytes zip (inc (long manifest-limit)))
            _ (when (> (alength manifest) (long manifest-limit)) (invalid!))
            {:strs [source values inventory omissions] :as body} (manifest-object manifest)
            path (get source "path")]
        (when-not (and (= #{"source" "values" "inventory" "omissions"} (set (keys body)))
                       (names? inventory 256) (names? omissions 4096)
                       (row? source source-limit) (= #{"size" "digest" "path" "encoding"} (set (keys source)))
                       (= "utf-8" (get source "encoding")) (= "helpers.txt" path)
                       (map? values) (<= (count values) 1024)
                       (every? #(and (row? % value-limit) (= #{"size" "digest"} (set (keys %)))) (vals values))
                       (<= (reduce + 0 (map #(get % "size") (vals values))) total-limit))
          (invalid!))
        (entry! zip path)
        (let [text (utf8 (artifact! zip source))
              files (reduce (fn [m row]
                              (let [path (str (get row "digest") ".bin")]
                                (when (and (contains? m path) (not= row (get m path))) (invalid!))
                                (assoc m path row))) {} (vals values))]
          (when-not (= entries (+ 2 (count files))) (invalid!))
          (loop [left files data {}]
            (if-let [entry (.getNextEntry zip)]
              (let [file (.getName entry)
                    row (get left file)]
                (when-not row (invalid!))
                (recur (dissoc left file) (assoc data (get row "digest") (artifact! zip row))))
              (do (when (seq left) (invalid!))
                  {:source text :values (update-vals values #(get data (get % "digest")))}))))))))
