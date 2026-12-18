(ns session-wire
  "Bounded control and bulk frames on the inherited pipes."
  (:require [cheshire.core :as json]
            [cheshire.factory :as factory])
  (:import [java.io BufferedInputStream ByteArrayOutputStream OutputStream PrintStream StringReader]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent ArrayBlockingQueue Semaphore]))

(def max-id 9007199254740991)
(def ceilings
  {"frame_bytes" 20971520 "depth" 64 "source_inline_bytes" 65536 "source_bytes" 4194304
   "args_bytes" 1048576 "tool_result_bytes" 1048576 "pending_invokes" 16
   "metadata_bytes" 65536 "configure_bytes" 262144 "display_bytes" 65536
   "state_bytes" 268435456
   "output_bytes" 8388608 "output_events" 2048 "output_event_bytes" 16384
   "pending_output_bytes" 2097152 "inbound_work_bytes" 33554432})

(defn fail! [code message] (throw (ex-info message {:code code})))
(defn id? [x] (and (integer? x) (<= 1 x max-id)))
(defn utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))
(defn size [s] (alength (utf8 s)))
(defn decode ^String [^bytes raw] (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap raw))))
(defn now-ms [] (quot (System/nanoTime) 1000000))
(defn daemon [name f] (doto (Thread. ^Runnable f ^String name) (.setDaemon true)))

(defn clip
  "Return a UTF-8 prefix no larger than n bytes."
  [^String text n]
  (let [raw (utf8 text) end (alength raw)]
    (if (<= end n) text
        (let [cut (loop [i n] (if (= 128 (bit-and 192 (aget raw i))) (recur (dec i)) i))]
          (String. raw 0 (int cut) StandardCharsets/UTF_8)))))

(defn strict-factory [depth]
  (factory/make-json-factory {:allow-unquoted-control-chars false :strict-duplicate-detection true
                              :max-input-token-count 100000 :max-input-nesting-depth depth :max-output-nesting-depth depth}))

(defn parse-value! [json-factory ^String text]
  (binding [factory/*json-factory* json-factory]
    (let [[value :as items] (take 2 (json/parsed-seq (StringReader. text)))]
      (when-not (= 1 (count items)) (fail! "invalid_frame" "Send one JSON value."))
      value)))

(defn parse! [json-factory ^String text]
  (let [value (parse-value! json-factory text)]
    (when-not (map? value) (fail! "invalid_frame" "Send one JSON object per line."))
    value))

(defn read-line!
  "Read at most limit encoded bytes including the required LF."
  [^BufferedInputStream in limit]
  (let [raw (ByteArrayOutputStream.) chunk (byte-array 8192)]
    (loop []
      (.mark in (alength chunk))
      (let [n (.read in chunk)]
        (if (neg? n)
          (when (pos? (.size raw)) (fail! "invalid_frame" "The last frame has no line feed."))
          (let [lf (.indexOf (String. chunk 0 n StandardCharsets/ISO_8859_1) 10)
                bytes (if (neg? lf) n lf)]
            (when (>= (+ (.size raw) bytes) limit)
              (fail! "frame_limit" "The frame exceeds the byte limit."))
            (.write raw chunk 0 bytes)
            (if (neg? lf)
              (recur)
              (do (when (< (inc lf) n)
                    (.reset in)
                    (.skipNBytes in (inc lf)))
                  (.toByteArray raw)))))))))

(defn encode!
  "Generate JSON into a bounded byte buffer before admission."
  [json-factory value limit newline?]
  (let [raw (ByteArrayOutputStream.)
        write! (fn [^bytes bytes off len]
                 (when (> (+ (.size raw) len) limit)
                   (fail! "frame_limit" "The JSON exceeds the byte limit."))
                 (.write raw bytes (int off) (int len)))
        out (proxy [OutputStream] []
              (write
                ([bytes] (if (number? bytes)
                           (write! (byte-array [(unchecked-byte bytes)]) 0 1)
                           (write! bytes 0 (alength ^bytes bytes))))
                ([bytes off len] (write! bytes off len))))]
    (binding [factory/*json-factory* json-factory]
      (with-open [writer (java.io.OutputStreamWriter. out StandardCharsets/UTF_8)]
        (json/generate-stream value writer)
        (when newline? (.write ^java.io.Writer writer "\n"))))
    (.toByteArray raw)))

(def bulk-bytes 65536)

(defn read-frame!
  "Return a JSON byte array, a bulk pair, or nil at EOF."
  [^BufferedInputStream in limit]
  (.mark in 1)
  (let [tag (.read in)]
    (cond
      (neg? tag) nil
      (pos? tag) (do (.reset in) (read-line! in limit))
      :else (let [header (.readNBytes in 12)]
              (when-not (= 12 (alength header)) (fail! "invalid_frame" "Partial bulk header."))
              (let [buffer (ByteBuffer/wrap header) id (.getLong buffer) n (.getInt buffer)]
                (when-not (and (id? id) (<= 0 n bulk-bytes)) (fail! "invalid_frame" "Invalid bulk header."))
                (let [raw (.readNBytes in n)]
                  (when-not (= n (alength raw)) (fail! "invalid_frame" "Partial bulk payload."))
                  [id raw]))))))

(defn transport [out]
  {:out out :urgent (ArrayBlockingQueue. 256) :ordered (ArrayBlockingQueue. 2050)
   :bulk (ArrayBlockingQueue. 1) :input (atom nil)
   :wake (Semaphore. 0) :queued-output (atom 0) :queued-control (atom 0) :queued-invokes (atom 0)
   :limits (atom ceilings) :json (atom (strict-factory 64)) :writing (atom nil)})

(defn send-bulk! [{:keys [^Semaphore wake ^ArrayBlockingQueue bulk]} id ^bytes raw]
  (let [length (alength raw)]
    (loop [offset 0]
      (let [n (min (- length offset) bulk-bytes)
            buffer (doto (ByteBuffer/allocate (+ 13 n))
                     (.put (byte 0)) (.putLong (long id)) (.putInt (int n)) (.put raw (int offset) (int n)))
            written (promise)]
        (.put bulk [(.array buffer) written])
        (.release wake)
        @written
        (when (< (+ offset n) length) (recur (+ offset n)))))))

(defn send!
  "Enqueue one encoded frame. The caller serializes producers. Output and new invokes can fail admission."
  [{:keys [^Semaphore wake limits json queued-output queued-control queued-invokes]
    :as peer} lane frame close?]
  (let [lossy? (contains? #{:output :invoke} lane)
        [used cap] (case lane
                     :output [queued-output (get @limits "pending_output_bytes")]
                     :invoke [queued-invokes (* 2 1024 1024)]
                     [queued-control (* 4 1024 1024)])
        ^ArrayBlockingQueue queue (if (contains? #{:urgent :invoke} lane) (:urgent peer) (:ordered peer))
        fail! (fn [] (when-not lossy? (System/exit 1) (fail! "backlog_limit" "The reply queue is full.")))
        raw (try (encode! @json frame (min cap (get @limits "frame_bytes")) true)
                 (catch Exception e
                   (when-not lossy? (System/exit 1) (throw e))))]
    (when raw
      (let [n (alength ^bytes raw)]
        (if (and (<= (swap! used + n) cap) (.offer queue [raw used n close?]))
          (do (.release wake) true)
          (do (swap! used - n) (fail!)))))))

(defn writer! [{:keys [^PrintStream out ^Semaphore wake ^ArrayBlockingQueue urgent
                       ^ArrayBlockingQueue ordered ^ArrayBlockingQueue bulk writing]}]
  (try (loop []
         (.acquire wake)
         (let [[raw used n close? :as frame] (or (.poll urgent) (.poll ordered))
               [^bytes raw written] (if frame [raw nil] (.poll bulk))]
           (reset! writing (now-ms))
           (.write out raw 0 (alength raw))
           (.flush out)
           (when (.checkError out) (System/exit 1))
           (reset! writing nil)
           (if frame (swap! used - n) (deliver written true))
           (if close? (System/exit 0) (recur))))
       (catch Throwable _ (System/exit 1))))
