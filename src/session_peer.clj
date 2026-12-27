(ns session-peer
  "The session peer. The reader admits requests; workers evaluate and transfer state."
  (:require [session-eval :as guest-eval]
            [session-state :as state]
            [session-tools :as tools]
            [session-wire :as wire]
            [vis.internal.session-process :as processes]
            [vis.internal.wire :refer [error-text]])
  (:import [java.io BufferedInputStream BufferedReader ByteArrayInputStream OutputStream OutputStreamWriter StringReader]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent ArrayBlockingQueue]))

(def ^:private unwind-ms 150)
(def ^:private write-ms 1000)

(defn- check! [condition code message]
  (when-not condition (wire/fail! code message)))

(defn- fault
  ([peer code message] (fault peer code message nil))
  ([peer code message place]
   (let [max-bytes (min 4096 (get @(:limits peer) "metadata_bytes"))
         place (when place (str "\n" place))
         ;; A long message must not push its place out.
         text (wire/clip (or (not-empty message) "The request failed.")
                         (max 0 (- max-bytes (wire/size (or place "")))))]
     {:code code :message (or (not-empty (wire/clip (str text place) max-bytes)) "?")})))

(defn- exception-fault
  ([peer fallback e] (exception-fault peer fallback e nil))
  ([peer fallback e place]
   (let [code (:code (ex-data e))]
     (fault peer (if (and (string? code) (<= 1 (wire/size code) 128)) code fallback) (error-text e) place))))

(defn- reply! [peer id value]
  (wire/send! peer :urgent {:id id :value value} false))

(defn- fault! [peer id code message]
  (wire/send! peer :urgent {:id id :error (fault peer code message)} false))

(defn- denied-socket? [e]
  (some (fn [cause]
          (and (instance? java.net.SocketException cause)
               (re-find #"(?i)permission denied|operation not permitted|access denied"
                        (or (ex-message cause) ""))))
        (take 8 (take-while some? (iterate ex-cause e)))))

(defn- eval-fault [peer source at e]
  (let [{:keys [error place outside]} (guest-eval/failure e *file*)
        [start end] (or (guest-eval/place-span source place) at)
        bytes-to #(wire/size (subs source 0 %))]
    (cond-> (if (denied-socket? error)
              (fault peer "eval_error"
                     (str "Network access denied. Direct access to the Vis gateway is blocked. "
                          "Use the functions in bb. Run (apropos \"session\") to find them."))
              (exception-fault peer "eval_error" error
                               (guest-eval/outside-place (:guest peer) @(:definitions peer) outside)))
      end (assoc :span {:start (bytes-to start) :end (bytes-to end)}))))

(defn- append-output!
  [{:keys [lock active limits] :as peer} ticket stream ^bytes raw off len]
  (locking lock
    (when (identical? ticket @active)
      (let [{:keys [seq bytes truncated]} @(:output ticket)
            cap (get @limits "output_event_bytes")
            total-cap (get @limits "output_bytes")
            end (+ off len)]
        (loop [pos off used bytes n seq]
          (when (and (< pos end) (not truncated))
            (let [stop (loop [i (min end (+ pos (min cap (- total-cap used))))]
                         (if (and (< i end) (= 128 (bit-and 192 (aget raw i)))) (recur (dec i)) i))
                  size (- stop pos)]
              (if (and (pos? size) (< n (get @limits "output_events"))
                       (wire/send! peer :output {:event "output" :eval (:id ticket) :seq (inc n) :stream stream
                                                 :text (String. raw (int pos) (int size) StandardCharsets/UTF_8)} false))
                (do (reset! (:output ticket) {:seq (inc n) :bytes (+ used size) :truncated false})
                    (recur stop (+ used size) (inc n)))
                (swap! (:output ticket) assoc :truncated true)))))))))

(defn- output-writer [peer ticket stream]
  (let [out (proxy [OutputStream] []
              (write
                ([raw] (if (number? raw)
                         (append-output! peer ticket stream (byte-array [(unchecked-byte raw)]) 0 1)
                         (append-output! peer ticket stream raw 0 (alength ^bytes raw))))
                ([raw off len] (append-output! peer ticket stream raw off len))))]
    (OutputStreamWriter. out StandardCharsets/UTF_8)))

(defn- render [peer value]
  (let [max-bytes (get @(:limits peer) "display_bytes")
        display #(wire/clip (binding [*print-level* 8 *print-length* 64] (pr-str value)) max-bytes)]
    (try
      (let [normalized (tools/json-value value max-bytes)
            _ (wire/encode! @(:json peer) normalized max-bytes false)]
        (cond-> {:value normalized}
          ;; Retain a small native rendering. Large strings need no second copy on the wire.
          (and (some? value) (not (string? value)))
          (assoc :display (display))))
      ;; Bytes and other non-JSON values still show their print.
      (catch Exception _ (try {:display (display)} (catch Exception _ {}))))))

(defn- source-text! [{:keys [limits]} {:strs [text] :as source} stream]
  (case (set (keys source))
    #{"text"} (do (check! (and (string? text) (<= (wire/size text) (get @limits "source_inline_bytes")))
                           "source_limit" "Inline source exceeds its byte limit.")
                   text)
    #{"blob"} (wire/decode (state/read-blob! stream))
    (wire/fail! "invalid_source" "Give inline text or a blob.")))

(defn- keep-definition!
  "Keep the last source of each definition, in the order it was first written."
  [definitions {:keys [name source] :as entry}]
  (swap! definitions
         (fn [entries]
           (if-let [at (first (keep-indexed (fn [i e] (when (if name (= name (:name e))
                                                               (= source (:source e)))
                                                      i))
                                            entries))]
             (assoc entries at entry)
             (conj entries entry))))
  nil)

(defn- eval-block! [{:keys [guest lock definitions] :as peer} ticket {:strs [source name] :keys [input]}]
  (let [started (locking lock
                  (when-not @(:interrupted ticket)
                    (reset! (:running ticket) true)
                    true))]
    (when started
      (let [src (source-text! peer source input) at (atom nil)]
        (with-open [^OutputStreamWriter out (output-writer peer ticket "stdout")
                    ^OutputStreamWriter err (output-writer peer ticket "stderr")]
          (binding [*ns* guest *file* (or name (str "<block " (:id ticket) ">")) *out* out *err* err
                    *in* (BufferedReader. (StringReader. ""))
                    guest-eval/*at* at tools/*ticket* ticket
                    processes/*call* (tools/shell-invoker peer (:revision ticket))]
            (try
              (let [value (guest-eval/read-block
                            guest src
                            #(let [v (eval %)]
                               (.flush out) (.flush err)
                               (when-let [entry (guest-eval/definition % guest-eval/*form-text*)]
                                 (keep-definition! definitions (if (:name entry) (assoc entry :function @v) entry)))
                               v))]
                (assoc (render peer value) :status "ok"))
              ;; The mark asks Babashka for the place of the error. It works only as the one catch;
              ;; an error that Babashka does not wrap goes on to `start-eval!`.
              (catch ^:sci/error Exception e {:status "error" :fault (eval-fault peer src @at e)}))))))))

(defn- finish-eval! [{:keys [active phase] :as peer} ticket result reusable?]
  ;; The wait thread calls this after join. A timed-out CPU block is never reused.
  (when (identical? @active ticket)
    (let [pending (tools/close-calls! peer ticket)
          {:keys [seq truncated]} @(:output ticket)
          result (cond
                   @(:interrupted ticket) {:status "interrupted"}
                   (and (pos? pending) (= "ok" (:status result)))
                   {:status "error" :fault (fault peer "unawaited_call" "Deref, gather or cancel every tool call.")}
                   :else result)]
      (reset! active nil)
      (when-not reusable? (swap! phase assoc :closing true))
      (wire/send! peer :ordered {:id (:id ticket) :value (assoc result :reusable reusable?
                                                               :last_seq seq :truncated truncated)}
                  (not reusable?)))))

(def ^:private worker-frame ["java.util.concurrent.ThreadPoolExecutor$Worker" "run"])
(def ^:private parked-frame ["java.util.concurrent.ThreadPoolExecutor" "getTask"])

(defn- frame?
  "True when the thread stack holds this class and method."
  [^Thread thread [class-name method-name]]
  (boolean (some (fn [^StackTraceElement frame]
                   (and (= class-name (.getClassName frame)) (= method-name (.getMethodName frame))))
                 (.getStackTrace thread))))

(defn- settled?
  "True when a thread that outlived the eval runs no guest code.
  A pooled worker parked between tasks is idle: the runtime, the JDK process reaper
  and a pool warmed by an earlier eval all leave one behind.
  A pooled worker that still runs a task carries guest code, in a fresh or warm pool."
  [existing thread current live]
  (cond
    (or (identical? current live) (identical? thread live)) true
    (frame? live worker-frame) (frame? live parked-frame)
    :else (contains? existing live)))

(defn- start-eval! [{:keys [lock active phase service-threads] :as peer} {:strs [id revision] :as frame}]
  (let [holder (promise)
        result (promise)
        thread (wire/daemon "session-eval"
                            #(deliver result
                                      (try (eval-block! peer @holder frame)
                                           (catch Throwable e {:status "error" :fault (exception-fault peer "eval_error" e)}))))
        ;; A started service thread may not be visible in the JVM snapshot yet.
        existing (into (set service-threads) (keys (Thread/getAllStackTraces)))
        ticket {:id id :revision revision :thread thread :interrupted (atom nil) :running (atom false)
                :calls (atom {}) :updates (ArrayBlockingQueue. 1) :output (atom {:seq 0 :bytes 0 :truncated false})}
        reap (wire/daemon "session-eval-reap"
                          #(try (.join ^Thread thread)
                                (let [current (Thread/currentThread)
                                      ;; GraalVM can still report the joined thread while
                                      ;; it detaches. It cannot run more guest code.
                                      clean? (every? (partial settled? existing thread current)
                                                     (keys (Thread/getAllStackTraces)))
                                      report (if clean? @result
                                                 {:status "error" :fault (fault peer "background_work" "Native background work outlived eval.")})]
                                  (locking lock (finish-eval! peer ticket report clean?)))
                                (catch Throwable _ (System/exit 1))))]
    (swap! phase assoc :evaluated true)
    (reset! active ticket)
    (deliver holder ticket)
    (.start ^Thread thread)
    (.start ^Thread reap)))

(defn- interrupt! [{:keys [active] :as peer} {:strs [id eval]}]
  (if-let [ticket (when (= eval (:id @active)) @active)]
    (do (reply! peer id "accepted")
        (when (compare-and-set! (:interrupted ticket) nil (wire/now-ms))
          (when @(:running ticket) (.interrupt ^Thread (:thread ticket)))))
    (reply! peer id "already_done")))

(defn- watch! [{:keys [lock active writing] :as peer}]
  (try (while true
         (Thread/sleep 10)
         (let [now (wire/now-ms)]
           (when-let [started @writing]
             (when (>= (- now started) write-ms) (System/exit 1)))
           (locking lock
             (when-let [at (some-> @active :interrupted deref)]
               (when (>= (- now at) unwind-ms) (finish-eval! peer @active nil false))))))
       (catch Throwable _ (System/exit 1))))

(defn- state-op! [{:keys [phase lock limits json] :as peer} id restore? run!]
  (swap! phase assoc :busy true)
  (.start ^Thread
          (wire/daemon "session-state"
                       #(try (let [result (try {:value (run!)}
                                               (catch Exception e {:error (exception-fault peer "invalid_state" e)}))
                                   result (try (wire/encode! @json result (get @limits "metadata_bytes") false) result
                                               (catch Exception _ {:error (fault peer "metadata_limit" "Checkpoint metadata exceeds its limit.")}))
                                   poisoned? (and restore? (contains? result :error))]
                               (locking lock
                                 (swap! phase assoc :busy false :closing poisoned?)
                                 (when restore? (swap! phase assoc :restored true))
                                 (wire/send! peer :urgent (assoc result :id id) poisoned?)))
                             (catch Throwable _ (System/exit 1))))))

(defn- hello! [{:keys [limits phase json] :as peer} {:strs [id protocol_version role features] offered "limits"}]
  ;; Vis drops the per-eval call cap; a gateway that still offers it is not refused.
  (let [offered (cond-> offered (map? offered) (dissoc "invokes_per_eval"))]
  (check! (and (= 2 protocol_version) (= "session" role)) "unsupported_protocol" "Use the session role with protocol version 2.")
  (check! (and (map? offered) (= (set (keys wire/ceilings)) (set (keys offered)))
               (every? (fn [[key limit]] (and (integer? limit) (<= 1 limit (get wire/ceilings key)))) offered)
               (vector? features) (= (count features) (count (set features)))
               (<= (count features) 32) (every? #(and (string? %) (re-matches #"[a-z][a-z0-9_-]*" %)) features))
          "invalid_hello" "Invalid limits or features.")
  (let [selected (-> offered
                     (update "frame_bytes" min (* 2 1024 1024) (get offered "inbound_work_bytes")))]
    (reply! peer id {:protocol_version 2 :role "session" :codec state/codec :features [] :limits selected})
    (reset! limits selected)
    (reset! json (wire/strict-factory (get selected "depth")))
    (swap! phase assoc :hello true))))

(def ^:private shapes
  {"hello" #{"role" "protocol_version" "limits" "features"}
   "configure" #{"revision" "context" "tools"}
   "eval" #{"revision" "source"}
   "interrupt" #{"eval" "reason"}
   "capture" #{"sink"}
   "restore" #{"source" "codec"}
   "shutdown" #{}})

(defn- validate-request! [op frame]
  (let [keys (set (keys frame))
        required (some-> (get shapes op) (conj "id" "op"))
        name? (and (= "eval" op) (contains? keys "name"))]
    (check! (and required (= required (cond-> keys name? (disj "name")))
                 (or (not name?) (let [name (get frame "name")]
                                   (and (string? name) (<= 1 (wire/size name) 1024)))))
            "invalid_frame" "Unknown or malformed request.")))

(defn- dispatch! [{:keys [phase active limits json] :as peer} {:strs [id op revision context tools] :keys [input] :as frame}]
  (let [{:keys [hello configured busy evaluated restored closing]} @phase]
    (check! (if hello (not= op "hello") (= op "hello")) "invalid_frame" "Hello must be the first request.")
    (when-not closing
      (try
        (when-not (= op "interrupt")
          (check! (not (or busy @active)) "busy" "The peer is not idle."))
        (case op
          "hello" (hello! peer frame)
          "configure" (do (check! (and (wire/id? revision) (> revision (or configured 0)) (map? context) (vector? tools))
                                   "invalid_configure" "Give a fresh revision, context and tools.")
                          (wire/encode! @json (select-keys frame ["context" "tools"]) (get @limits "configure_bytes") false)
                          (tools/configure! peer revision context tools)
                          (swap! phase assoc :configured revision)
                          (reply! peer id {}))
          "eval" (do (check! (and configured (= revision configured)) "stale_revision" "Configure this revision before eval.")
                     (start-eval! peer frame))
          "interrupt" (do (check! (and (wire/id? (get frame "eval")) (contains? #{"user" "deadline" "stop"} (get frame "reason")))
                                   "invalid_interrupt" "Give a target eval and reason.")
                          (interrupt! peer frame))
          "capture" (do (check! configured "not_configured" "Configure the peer before capture.")
                        (state-op! peer id false #(state/capture! peer id (get frame "sink"))))
          "restore" (do (check! (and configured (not evaluated) (not restored))
                                 "invalid_state" "Restore only once into a fresh configured peer.")
                        (state-op! peer id true #(do (check! (= state/codec (get frame "codec")) "unsupported_codec" "Unsupported checkpoint codec.")
                                                     (state/restore! peer input) {})))
          "shutdown" (do (swap! phase assoc :closing true)
                         (wire/send! peer :urgent {:id id :value {}} true)))
        (catch clojure.lang.ExceptionInfo e
          (let [{:keys [code message]} (exception-fault peer "invalid_request" e)]
            (fault! peer id code message)))))))

(defn- request-input! [{:keys [limits] :as peer} {:strs [id op source] :as frame}]
  (if-let [[ref limit] (case op
                        "eval" (when-let [blob (get source "blob")] [blob "source_bytes"])
                        "restore" [source "state_bytes"]
                        nil)]
    (assoc frame :input (state/open-input! peer id ref (get @limits limit)))
    frame))

(defn- read-loop! [{:keys [lock phase limits json input] :as peer} in]
  (loop [last-id 0]
    (if-let [raw (wire/read-frame! in (get @limits "frame_bytes"))]
      (if (vector? raw)
        (do (when-let [stream (state/route-chunk! peer raw)]
              (locking lock (tools/finish-reply! peer stream)))
            (recur last-id))
        (let [{:strs [id op] :as frame} (wire/parse! @json (wire/decode raw))]
          (check! (wire/id? id) "invalid_frame" "Give a positive JS-safe ID.")
          (if (string? op)
            (do (check! (> id last-id) "invalid_frame" "Request IDs must increase.")
                (validate-request! op frame)
                (locking lock (dispatch! peer (request-input! peer frame)))
                (recur id))
            (do (locking lock
                  (check! (:hello @phase) "invalid_frame" "Hello must be the first request.")
                  (if (contains? frame "value_blob")
                    (tools/open-reply! peer frame)
                    (tools/reverse-reply! peer frame)))
                (recur last-id)))))
      (when @input (wire/fail! "invalid_frame" "Bulk stream is missing its end marker.")))))

(defn- serve! []
  ;; babashka.fs caches user.home on first use. Match the gateway's HOME.
  (when-let [home (not-empty (System/getenv "HOME"))]
    (System/setProperty "user.home" home))
  (let [in (BufferedInputStream. System/in)
        out System/out
        guest (create-ns 'vis.session)
        peer (assoc (wire/transport out) :guest guest :lock (Object.)
                    :active (atom nil) :phase (atom {}) :bindings (atom #{}) :has-shell (atom false)
                    :definitions (atom [])
                    :spaces (atom #{'vis 'vis.session})
                    :pending (atom {}) :reverse-id (atom 0))
        writer (wire/daemon "session-write" #(wire/writer! peer))
        watchdog (wire/daemon "session-watch" #(watch! peer))]
    (System/setIn (ByteArrayInputStream. (byte-array 0)))
    (System/setOut System/err)
    (binding [*ns* guest] (refer 'clojure.core))
    (processes/install!)
    (tools/install-deref!)
    (create-ns 'vis)
    (binding [*ns* guest] (refer 'session-tools :only '[gather]))
    (intern 'vis 'cancel tools/cancel-handle)
    (intern 'vis 'ctx {})
    (intern 'vis 'roots {})
    (intern 'vis 'defs
            (fn [& [name]]
              (let [excluded (keep (fn [[space member]] (when (= space (ns-name guest)) member)) @(:bindings peer))]
                (guest-eval/definitions guest excluded name))))
    (tools/install-source!)
    (.start ^Thread writer)
    (.start ^Thread watchdog)
    (read-loop! (assoc peer :service-threads [writer watchdog]) in)))

(serve!)
