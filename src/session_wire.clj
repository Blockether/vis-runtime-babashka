(ns session-wire
  "Private, bounded NDJSON transport. Socket IO never runs user code."
  (:require [cheshire.core :as json]
            [cheshire.factory :as factory])
  (:import [java.io BufferedInputStream ByteArrayOutputStream OutputStream StringReader]
           [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent ArrayBlockingQueue Semaphore]))

(def max-id 9007199254740991)
(def ceilings
  {"frame_bytes" 20971520 "depth" 64 "source_inline_bytes" 65536 "source_bytes" 4194304
   "args_bytes" 1048576 "tool_result_bytes" 1048576 "pending_invokes" 16 "invokes_per_eval" 4096
   "metadata_bytes" 65536 "display_bytes" 65536 "state_bytes" 268435456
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

(defn parse! [json-factory ^String text]
  (binding [factory/*json-factory* json-factory]
    (let [[value :as items] (take 2 (json/parsed-seq (StringReader. text)))]
      (when-not (and (= 1 (count items)) (map? value))
        (fail! "invalid_frame" "Send one JSON object per line."))
      value)))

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

(defn connect [path] (SocketChannel/open (UnixDomainSocketAddress/of path)))

(defn write! [^SocketChannel socket ^bytes raw]
  (let [buf (ByteBuffer/wrap raw)]
    (while (.hasRemaining buf) (.write socket buf))))

(defn transport [socket]
  {:socket socket :urgent (ArrayBlockingQueue. 256) :ordered (ArrayBlockingQueue. 2050)
   :wake (Semaphore. 0) :queued-output (atom 0) :queued-control (atom 0) :queued-invokes (atom 0)
   :limits (atom ceilings) :json (atom (strict-factory 64)) :writing (atom nil)})

(defn send!
  "Enqueue one encoded frame. The caller serializes producers. Output and new invokes can fail admission."
  [{:keys [^SocketChannel socket ^Semaphore wake limits json queued-output queued-control queued-invokes]
    :as peer} lane frame close?]
  (let [lossy? (contains? #{:output :invoke} lane)
        [used cap] (case lane
                     :output [queued-output (get @limits "pending_output_bytes")]
                     :invoke [queued-invokes (* 2 1024 1024)]
                     [queued-control (* 4 1024 1024)])
        ^ArrayBlockingQueue queue (if (contains? #{:urgent :invoke} lane) (:urgent peer) (:ordered peer))
        fail! (fn [] (when-not lossy? (.close socket) (fail! "backlog_limit" "The reply queue is full.")))
        raw (try (encode! @json frame (min cap (get @limits "frame_bytes")) true)
                 (catch Exception e
                   (when-not lossy? (.close socket) (throw e))))]
    (when raw
      (let [n (alength ^bytes raw)]
        (if (and (<= (swap! used + n) cap) (.offer queue [raw used n close?]))
          (do (.release wake) true)
          (do (swap! used - n) (fail!)))))))

(defn writer! [{:keys [^SocketChannel socket ^Semaphore wake ^ArrayBlockingQueue urgent
                       ^ArrayBlockingQueue ordered writing]}]
  (try (loop []
         (.acquire wake)
         (let [[raw used n close?] (or (.poll urgent) (.poll ordered))]
           (reset! writing (now-ms))
           (write! socket raw)
           (reset! writing nil)
           (swap! used - n)
           (if close?
             ;; Finish sending before the reader closes the socket. Winsock
             ;; can drop queued data when a peer closes the whole socket.
             (.shutdownOutput socket)
             (recur))))
       (catch java.io.IOException _ (.close socket))
       (catch InterruptedException _ (.close socket))))
