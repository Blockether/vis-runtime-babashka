(ns session-worker
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [session-checkpoint :as checkpoint]
            [session-eval :as guest]
            [session-migration :as migration]
            [session-bindings :as sdk]
            [session-services :as services]
            [session-transfer :as transfer]
            [vis.internal.context :as context]
            [vis])
  (:import [java.io BufferedInputStream BufferedReader ByteArrayOutputStream IOException OutputStream OutputStreamWriter StringReader]
           [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(def ^:private ^:const max-frame (* 20 1024 1024))

(def ^:private ^:const max-source 1048576)

(def ^:private ^:const max-id 9007199254740991)

(def ^:private ^:const max-pending 16)

(def ^:dynamic ^:private *block-id* nil)

(def ^:dynamic ^:private *tool-call* nil)

(def ^:private ^:const output-limit (* 64 1024))

(def ^:private ^:const chunk-limit 4096)

(def ^:private ^:const tick-ms 20)

(def ^:private ^:const unwind-ms 150)

(defn- now-ms ^long [] (quot (System/nanoTime) 1000000))

(defn- text-size ^long [^String s] (.codePointCount s 0 (.length s)))

(defn- text-at-most? [x ^long n] (and (string? x) (<= (text-size x) n)))

(defn- name? [x] (and (text-at-most? x 256) (not (str/blank? x))))

(defn- id?
  [x]
  (and (integer? x)
       (let [n (biginteger x)]
         (and (pos? (.signum n)) (<= (.bitLength n) 53)))))

(defn- fault [code message] {:code code :message message})

(defn- fail! [code message] (throw (ex-info message {:code code})))

(defn- read-frame!
  [^BufferedInputStream in ^long limit]
  (let [raw (ByteArrayOutputStream.)
        chunk (byte-array 8192)]
    (loop []
      (.mark in (alength chunk))
      (let [n (.read in chunk)
            lf (long (if (pos? n) (.indexOf (String. chunk 0 n StandardCharsets/ISO_8859_1) 10) -1))
            bytes (long (if (neg? lf) n lf))]
        (cond
          (= n -1) (when (pos? (.size raw)) (fail! "invalid_frame" "The last frame has no line feed."))
          (> (+ (.size raw) bytes) limit) (fail! "frame_limit" "The frame exceeds the byte limit.")
          :else (do (.write raw chunk 0 bytes)
                    (if (neg? lf)
                      (recur)
                      (do (when (< (inc lf) n)
                            (.reset in)
                            (.skipNBytes in (inc lf)))
                          (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8)
                                                   (ByteBuffer/wrap (.toByteArray raw))))
                                [frame :as frames] (take 2 (json/parsed-seq (StringReader. text)))]
                            (when-not (and (= 1 (count frames)) (map? frame))
                              (fail! "invalid_frame" "Send one JSON object on each line."))
                            frame)))))))))

(defn- frame-bytes [frame]
  (.getBytes (str (json/generate-string frame) "\n") StandardCharsets/UTF_8))

(defn- write-frame!
  [^SocketChannel socket frame ^long limit]
  (let [^bytes raw (if (bytes? frame) frame (frame-bytes frame))
        raw (if (<= (dec (alength raw)) limit)
              raw
              (if-let [id (:id frame)]
                (frame-bytes {:id id :error (fault "frame_limit" "The reply exceeds the byte limit.")})
                (fail! "frame_limit" "The output frame exceeds the byte limit.")))
        buffer (ByteBuffer/wrap raw)]
    (while (.hasRemaining buffer) (.write socket buffer))))

(defn- send!
  [{:keys [outbox frame-limit]} frame last?]
  (when-not (.offer ^ArrayBlockingQueue outbox [frame @frame-limit last?])
    (fail! "backlog_limit" "The reply queue is full.")))

(defn- reply! [peer id value] (send! peer {:id id :value value} false))

(defn- reject! [peer id code message] (send! peer {:id id :error (fault code message)} false))

(defn- output-buffer
  [^long limit]
  (let [limit (min (long output-limit) (long (quot (- limit 2048) 6)))]
    {:raw (byte-array limit) :limit limit :timed-events (volatile! 0)
     :end (volatile! 0) :next (volatile! 0) :sent (volatile! 0) :full? (volatile! false)}))

(defn- flush-output!
  [peer {:keys [block output]}]
  (let [{:keys [raw end sent]} output
        from (int @sent)
        to (int @end)]
    (when (< from to)
      (send! peer {:event "output" :block block :stream "stdout"
                   :data (String. ^bytes raw from (int (- to from)) StandardCharsets/UTF_8)} false)
      (vreset! sent to))))

(defn- utf8-width ^long [^long b] (cond (< b 0x80) 1 (< b 0xe0) 2 (< b 0xf0) 3 :else 4))

(defn- append-byte!
  [peer {{:keys [raw limit end next sent full?]} :output :as call} ^long pos ^long b]
  ;; Only the UTF-8 encoder writes here. Keep the end of the last complete character.
  (when (= pos (long @end))
    (let [boundary (+ pos (utf8-width (bit-and b 0xff)))]
      (vreset! next boundary)
      (when (> (- boundary (long @sent)) (long chunk-limit)) (flush-output! peer call))
      (when (> boundary (long limit)) (vreset! full? true))))
  (when-not @full?
    (aset-byte ^bytes raw (int pos) (unchecked-byte b))
    (when (= (inc pos) (long @next)) (vreset! end (inc pos)))
    true))

;; Clojure ends a printed line with the platform line separator. Output uses "\n" on
;; every platform, so on Windows the writer turns each CR LF pair into LF.
(def ^:private crlf? (= "\r\n" (System/lineSeparator)))

(defn- block-writer
  [{:keys [lock active socket failure] :as peer} id]
  (let [pos (volatile! 0)
        cr (volatile! false)
        put! (fn [call ^long b]
               (when (and (not @(:full? (:output call))) (append-byte! peer call @pos b))
                 (vswap! pos #(inc (long %)))))
        guarded! (fn [f]
                   (locking lock
                     (when-let [call @active]
                       (when (and (= id (:id call)) (or (identical? (:thread call) (Thread/currentThread))
                               (and *tool-call* (not @(:cancelled *tool-call*)))))
                         (try (f call)
                              (catch Exception e
                                (reset! failure e)
                                (.close ^SocketChannel socket)
                                (throw e)))))))
        append! (fn [^bytes raw ^long off ^long len]
                  (guarded!
                    (fn [call]
                      (loop [i off]
                        (when (< i (+ off len))
                          (let [b (long (aget raw i))]
                            (cond
                              (not crlf?) (put! call b)
                              @cr (do (vreset! cr (= b 13))
                                      (when-not (= b 10) (put! call 13))
                                      (when-not (= b 13) (put! call b)))
                              (= b 13) (vreset! cr true)
                              :else (put! call b)))
                          (recur (inc i)))))))
        stream (proxy [OutputStream] []
                 (write
                   ([x] (if (number? x)
                          (append! (byte-array [(unchecked-byte x)]) 0 1)
                          (append! x 0 (alength ^bytes x))))
                   ([raw off len] (append! raw off len)))
                 (flush []
                   (when @cr
                     (vreset! cr false)
                     (guarded! #(put! % 13)))))]
    (OutputStreamWriter. stream StandardCharsets/UTF_8)))

(defn- wire-value
  [value]
  (let [nodes (volatile! 16384)
        chars (volatile! max-source)
        too-large! #(fail! "value_limit" "The value exceeds the session result limit.")]
    (letfn [(text [x limit]
              (when (or (not (text-at-most? x limit)) (neg? (vswap! chars - (count x))))
                (too-large!))
              x)
            (encode [x depth]
              (when (or (> depth 32) (neg? (vswap! nodes dec))) (too-large!))
              (cond
                (or (nil? x) (boolean? x)) x
                (integer? x) (if (<= (- max-id) x max-id) x (too-large!))
                (number? x) (let [n (double x)] (when (Double/isFinite n) n))
                (string? x) (text x max-source)
                (keyword? x) (text (subs (str x) 1) max-source)
                (or (symbol? x) (char? x) (uuid? x) (var? x)) (text (str x) max-source)
                (map? x) (do (when (> (count x) 1024) (too-large!))
                             (reduce-kv (fn [m k v]
                                          (when-not (or (string? k) (keyword? k) (symbol? k) (number? k))
                                            (fail! "value_type" "Use strings, names or numbers as result keys."))
                                          (let [key (text (if (keyword? k) (subs (str k) 1) (str k)) 256)]
                                            (when (contains? m key)
                                              (fail! "value_type" "The result keys must be distinct as text."))
                                            (assoc m key (encode v (inc depth)))))
                                        {} x))
                (coll? x) (into [] (map-indexed (fn [i v]
                                                  (when (= i 1024) (too-large!))
                                                  (encode v (inc depth)))) x)
                :else nil))]
      (encode value 0))))

(defn- drain!
  [{:keys [pending]} error]
  (doseq [[_ result] (first (reset-vals! pending {}))]
    (deliver result {"error" (update-keys error name)})))

(defn- check-call!
  [{:keys [active closing tools]} id token]
  (when-not (identical? token (get-in @tools [id :token]))
    (sdk/fail! "stale_binding" "The tool binding is no longer active."))
  (when-not (and *block-id* (= *block-id* (:id @active)))
    (sdk/fail! "no_active_block" "The call does not belong to the active block."))
  (when @closing
    (sdk/fail! (update-keys (get-in @active [:interrupted :error]) name))))

(defn- rpc-start!
  [{:keys [lock active pending reverse-id frame-limit] :as peer} service token payload!]
  (locking lock (check-call! peer service token))
  (let [payload (wire-value (payload!))]
    (locking lock
      (check-call! peer service token)
      (when (some-> *tool-call* :cancelled deref)
        (sdk/fail! "cancelled" "The tool call was cancelled."))
      (when (>= (count @pending) max-pending)
        (sdk/fail! "pending_limit" "Too many host calls are waiting."))
      (let [id (inc @reverse-id)
            result (promise)
            raw (frame-bytes {:id id :op "host_call" :call (:block @active)
                              :service service :payload payload})]
        (when (> (dec (alength ^bytes raw)) @frame-limit)
          (sdk/fail! "frame_limit" "The host call exceeds the byte limit."))
        (when (> id max-id)
          (sdk/fail! "request_limit" "The worker has no more request IDs."))
        (send! peer raw false)
        (reset! reverse-id id)
        (swap! pending assoc id result)
        (when *tool-call*
          (reset! (:wire *tool-call*) id)
          (deliver (:started *tool-call*) nil))
        [id result]))))

(defn- rpc-take!
  [{:keys [lock pending]} [id result]]
  (try (let [{:strs [value error]} @result]
         (if error (sdk/fail! error) value))
       (catch InterruptedException e
         (if-let [error (get (deref result 0 nil) "error")]
           (sdk/fail! error)
           (throw e)))
       (finally (locking lock (swap! pending dissoc id)))))

(defn- host-call! [peer service token payload!]
  (rpc-take! peer (rpc-start! peer service token payload!)))

(defn- cancel-local!
  [{:keys [lock pending]} {:keys [wire cancelled result]}]
  (locking lock
    (when (compare-and-set! cancelled false true)
      (let [error {"code" "cancelled" "message" "The tool call was cancelled."}]
        (deliver result {:error (ex-info (get error "message") {:code "cancelled" ::sdk/fault true})})
        (when-let [id @wire]
          (when-let [reply (get @pending id)]
            (swap! pending dissoc id)
            (deliver reply {"error" error})))))))

(defn- await-tool!
  "Keep the eval's interrupt fault even after EOF detaches its ticket."
  [signal interruption]
  (let [value (try @signal (catch InterruptedException e e))]
    (when-let [error @interruption] (sdk/fail! (update-keys error name)))
    (if (instance? InterruptedException value) (throw value) value)))

(defn- start-tool!
  [{:keys [lock active] :as peer} tool call!]
  (let [entry {:tool tool :at (some-> guest/*at* deref) :wire (atom nil)
               :cancelled (atom false) :started (promise) :result (promise)}
        {:keys [started result]} entry
        key (Object.)
        {:keys [calls interruption]} (locking lock
                                       (let [{:keys [id calls] :as ticket} @active]
                                         (when-not (and *block-id* (= *block-id* id) (some? @calls))
                                           (sdk/fail! "no_active_block" "The call does not belong to the active block."))
                                         (when (>= (count @calls) 1024)
                                           (sdk/fail! "pending_limit" "Deref or cancel earlier tool calls first."))
                                         (swap! calls assoc key entry)
                                         ticket))
        take! (fn []
                (try
                  (let [{:keys [value error]} (await-tool! result interruption)]
                    (when @(:cancelled entry) (sdk/fail! "cancelled" "The tool call was cancelled."))
                    (if error (throw error) value))
                  (finally (swap! calls dissoc key))))
        cancel! (fn []
                  (locking lock
                    (when (contains? @calls key)
                      (cancel-local! peer entry)
                      (swap! calls dissoc key)
                      true)))]
    ;; Service adapters can issue more than one RPC. Run the whole adapter
    ;; concurrently, but hand back the handle only after the first frame is queued.
    (future
      (binding [*tool-call* entry]
        (let [out (try {:value (call!)} (catch Throwable e {:error e}))]
          (deliver result out)
          (deliver started out))))
    (await-tool! started interruption)
    (with-meta (reify clojure.lang.IDeref (deref [_] (take!))) {:vis/cancel-call cancel!})))

(defn- async-tool [peer tool f]
  (with-meta (fn [& args]
               (if *tool-call*
                 (apply f args)
                 (start-tool! peer tool #(apply f args))))
    (meta f)))

(defn- close-tool-calls!
  [{:keys [lock active] :as peer} id]
  (locking lock
    (when (= id (:id @active))
      (let [entries (vals (first (reset-vals! (:calls @active) nil)))]
        (doseq [entry entries] (cancel-local! peer entry))
        (sort-by (juxt (comp :line :at) (comp :column :at) :tool) entries)))))

(defn- bounded ^String [^String s] (subs s 0 (.offsetByCodePoints s 0 (min 4096 (text-size s)))))

(defn- guest-error
  "The fault of a failed block. With `source`, the message ends with the line
   where the block stopped, so the model can tell which call failed."
  ([code e] (guest-error code e nil nil))
  ([code e source at]
   (let [data (ex-data e)
         message (if (::sdk/fault data)
                   (let [m (ex-message e)] (if (str/blank? m) "The evaluation failed." m))
                   (guest/error-message e))
         hint (when source (try (guest/error-hint source e at) (catch Throwable _ nil)))]
     (cond-> (fault (if (::sdk/fault data) (:code data) code)
                    (cond-> (bounded message) hint (str "\n\n" (bounded hint))))
       (and (::sdk/fault data) (contains? data :data)) (assoc :data (:data data))))))

(defn- finish-eval!
  [{:keys [active closing] :as peer} {:keys [id output interrupted]} result]
  (close-tool-calls! peer id)
  (flush-output! peer @active)
  (let [value (if interrupted
                {:error (:error interrupted) :settled false}
                (assoc result :settled (not (contains? result :error))))
        value (assoc value :stdout (String. ^bytes (:raw output) (int 0) (int @(:end output)) StandardCharsets/UTF_8))]
    (reset! active nil)
    (drain! peer (fault "no_active_block" "The block has ended."))
    (send! peer {:id id :value value} (and @closing (nil? (:stop-id @closing))))))

(defn- excluded-names
  [{:keys [guest slots tools]}]
  (into (set (map symbol (keys @slots)))
        (keep (fn [{[space member] :target}] (when (= (ns-name guest) space) member)))
        (vals @tools)))

(defn- run-block
  [{:keys [guest history slots] :as peer} id source]
  (with-open [^OutputStreamWriter out (block-writer peer id)]
    (let [host-slots @slots
          {:keys [session roots]} (sdk/context host-slots)]
      (binding [*out* out *err* out *in* (BufferedReader. (StringReader. "")) *ns* guest
                *block-id* id vis/session session vis/roots roots guest/*at* (atom nil)
                context/*context* (services/sdk-context (:tools peer) #(host-call! peer %1 %2 %3) sdk/fail!)
                vis/*definitions* (partial guest/definitions guest history (excluded-names peer))]
        (let [result (try {:value (guest/read-block guest source
                                                     #(let [value (guest/eval-form guest history %)]
                                                        (.flush out) value))}
                          (catch Throwable e {:error (guest-error "eval_error" e source @guest/*at*)}))
              unawaited (close-tool-calls! peer id)
              result (if (seq unawaited)
                       (let [{:keys [at]} (first unawaited)
                             names (->> unawaited (take 8) (map (fn [{:keys [tool at]}]
                                                                (str tool (when-let [line (:line at)] (str " (line " line ")")))))
                                        (str/join ", "))
                             message (str "Deref, gather or cancel every tool call. Unawaited: " names
                                          (when (> (count unawaited) 8) ", …") ".")
                             error (guest-error "unawaited_call" (ex-info message {}) source at)]
                         (if (:error result)
                           (update-in result [:error :message] #(bounded (str % "\n\n" (:message error))))
                           {:error error}))
                       result)]
          (if (:error result)
            result
            (try (update result :value wire-value)
                 (catch Throwable e {:error (guest-error (or (:code (ex-data e)) "value_type") e)}))))))))

(defn- evaluate!
  [{:keys [lock active socket failure] :as peer} id source]
  (try (let [result (run-block peer id source)]
         (locking lock
           (when (= id (:id @active)) (finish-eval! peer @active result))))
       (catch Throwable e
         (reset! failure e)
         (.close ^SocketChannel socket))))

(defn- interrupt!
  [{:keys [active closing] :as peer} error stop-id]
  (let [call @active]
    (reset! closing {:stop-id stop-id})
    (reset! (:interruption call) error)
    (swap! active assoc :interrupted {:error error :until (+ (now-ms) (long unwind-ms))})
    (drain! peer error)
    (.interrupt ^Thread (:thread call))))

(defn- tick!
  [{:keys [lock active] :as peer}]
  (locking lock
    (when-let [{:keys [interrupted deadline output park] :as call} @active]
      (let [now (now-ms)]
        (cond
          interrupted (when (>= now (long (:until interrupted))) (finish-eval! peer call nil))
          (and park (>= now (long (:until park)))) (interrupt! peer (fault "timeout" "The eval park expired.") nil)
          (and deadline (not park) (>= now (long deadline))) (interrupt! peer (fault "timeout" "The block exceeded its time limit.") nil)
          (and (< (long @(:sent output)) (long @(:end output))) (< (long @(:timed-events output)) 128))
          (do (flush-output! peer call) (vswap! (:timed-events output) #(inc (long %)))))))))

(defn- writer-loop!
  [{:keys [^SocketChannel socket ^ArrayBlockingQueue outbox failure] :as peer}]
  (try (loop []
         (tick! peer)
         (if-let [[frame limit last?] (.poll outbox tick-ms TimeUnit/MILLISECONDS)]
           (do (write-frame! socket frame limit)
               (if last? (.shutdownOutput socket) (recur)))
           (recur)))
       (catch InterruptedException _ nil)
       (catch IOException _ nil)
       (catch Throwable e (reset! failure e))
       (finally (.close socket))))

(defn- daemon-thread
  [name run]
  (doto (Thread. ^Runnable run ^String name) (.setDaemon true)))

(defn- valid-limits?
  [x ^long depth]
  (and (<= depth 32)
       (cond (map? x) (and (<= (count x) 1024)
                           (every? (fn [[k v]] (and (text-at-most? k 256) (valid-limits? v (inc depth)))) x))
             (vector? x) (and (<= (count x) 1024) (every? #(valid-limits? % (inc depth)) x))
             (string? x) (text-at-most? x max-source)
             :else (or (number? x) (boolean? x) (nil? x)))))

(defn- bind-tools!
  [{:keys [tools mcp] :as peer} add remove]
  (when-not (and (vector? add) (<= (count add) 1024)
                 (every? (fn [{:strs [tool contract summary public_contract] :as row}]
                           (and (map? row) (every? #{"tool" "contract" "summary" "public_contract"} (keys row))
                                (name? tool) (map? contract) (valid-limits? contract 0)
                                (or (not (contains? row "public_contract"))
                                    (and (map? public_contract) (valid-limits? public_contract 0)))
                                (text-at-most? summary 4096))) add)
                 (vector? remove) (<= (count remove) 1024) (every? name? remove)
                 (= (count remove) (count (set remove))))
    (sdk/fail! "invalid_binding" "Give tool contracts and a list of IDs to remove."))
  (sdk/bind-tools! tools mcp add remove #(host-call! peer %1 %2 %3) (partial async-tool peer)))

(defn- bind!
  [{:keys [active guest slots tools mcp] :as peer} id op request]
  (if @active
    (reject! peer id "worker_busy" "Change bindings between blocks.")
    (try (case op
           "bind_tools" (do (when-not (= #{"op" "id" "add" "remove"} (set (keys request)))
                              (sdk/fail! "invalid_binding" "Give additions and removals."))
                            (bind-tools! peer (get request "add") (get request "remove")))
           "bind_data" (let [data (get request "slots")]
                         (when-not (and (= #{"op" "id" "slots"} (set (keys request)))
                                        (map? data) (valid-limits? data 0))
                           (sdk/fail! "invalid_binding" "Give data slots as an object."))
                         (sdk/bind-data! guest slots data)))
         (services/refresh-mcp! tools mcp @slots #(host-call! peer %1 %2 %3) sdk/fail! (partial async-tool peer))
         (reply! peer id nil)
         (catch clojure.lang.ExceptionInfo e
           (if (::sdk/fault (ex-data e))
             (send! peer {:id id :error (guest-error "invalid_binding" e)} false)
             (throw e))))))

(defn- reverse-reply!
  [{:keys [lock pending reverse-id]} {:strs [id value error] :as frame}]
  (let [fields (set (keys frame))]
    (when-not (and (id? id)
                   (or (and (= #{"id" "value"} fields) (valid-limits? value 0))
                       (and (= #{"id" "error"} fields) (map? error)
                            (every? #{"code" "message" "data"} (keys error))
                            (name? (get error "code")) (text-at-most? (get error "message") 4096)
                            (not (str/blank? (get error "message"))) (valid-limits? (get error "data") 0))))
      (fail! "invalid_frame" "Send a valid host reply.")))
  (locking lock
    (when (> (long id) (long @reverse-id))
      (fail! "invalid_frame" "The host reply does not match a worker request."))
    ;; A reply can arrive after the block or its guest future has ended.
    (when-let [result (get @pending id)]
      (swap! pending dissoc id)
      (deliver result frame))))

(defn- state!
  [{:keys [guest history active closing frame-limit] :as peer} id op request]
  (let [capture? (= op "capture")
        fields (set (keys request))
        valid? (if capture? (= fields #{"id" "op"})
                   (or (= fields #{"id" "op" "values"})
                       (and (= fields #{"id" "op" "values" "source"}) (string? (get request "source")))))]
    (cond
      @active (reject! peer id "worker_busy" "Use checkpoints between blocks.")
      (not valid?) (reject! peer id "invalid_state" "Give a checkpoint request with the correct fields.")
      :else (try (let [excluded (excluded-names peer)]
                   (if capture?
                     (reply! peer id (checkpoint/capture guest history excluded @frame-limit))
                     (let [prepared (checkpoint/prepare-restore (get request "source") (get request "values") excluded)]
                       (try (checkpoint/restore! guest history prepared)
                            (catch Throwable _
                              ;; A helper can fail after changing state. Do not admit another block.
                              (reset! closing {})
                              (fail! "restore_failed" "Checkpoint replay failed. Start a fresh worker.")))
                       (reply! peer id nil))))
                 (catch Exception e
                   (send! peer {:id id :error (fault (or (:code (ex-data e)) "capture_failed")
                                                     (if (:code (ex-data e)) (ex-message e)
                                                         "The checkpoint could not be captured."))} (some? @closing)))))))

(defn- park-eval!
  [{:keys [active] :as peer} {:strs [id op block budget_ms park] :as frame}]
  (let [current @active
        pausing? (= op "park_eval")
        now (now-ms)
        lease (:park current)
        deadline (:deadline current)]
    (cond
      (not (and (name? block)
                (if pausing?
                  (and (= #{"id" "op" "block" "budget_ms"} (set (keys frame)))
                       (integer? budget_ms) (<= 1 budget_ms 1810000))
                  (and (= #{"id" "op" "block" "park"} (set (keys frame))) (id? park)))))
      (reject! peer id "invalid_request" "Give the eval block and a valid park duration or ID.")
      (or (not= block (:block current)) (:interrupted current))
      (reject! peer id "unknown_call" "The eval block is not active.")
      pausing?
      (if (or lease (and deadline (<= deadline now)))
        (reject! peer id "invalid_park" "The eval block cannot enter a park.")
        (do (swap! active assoc :park {:id id :until (+ now budget_ms)
                                       :remaining (when deadline (- deadline now))})
            (reply! peer id {:park id})))
      (or (not= park (:id lease)) (<= (:until lease) now))
      (reject! peer id "invalid_park" "The requested eval park is not active.")
      :else
      (do (swap! active assoc :park nil :deadline (when-let [ms (:remaining lease)] (+ now ms)))
          (reply! peer id {:park park})))))

(defn- transfer-state!
  [{:keys [active guest history upload download closing] :as peer} id op request]
  (if @active
    (reject! peer id "worker_busy" "Transfer state between blocks.")
    (try
      (case op
        "state_chunk" (reply! peer id (transfer/chunk! upload download request))
        "capture_state" (do (when-not (= #{"id" "op"} (set (keys request))) (transfer/invalid!))
                            (reset! download nil)
                            (let [raw (checkpoint/capture-bundle guest history (excluded-names peer))]
                              (reset! download raw)
                              (reply! peer id (transfer/seal raw))))
        "migrate_state" (do (reset! download nil)
                            (let [raw (transfer/take-upload! upload (get request "seal") transfer/transfer-limit)
                                  _ (when-not (= #{"id" "op" "from" "seal"} (set (keys request))) (transfer/invalid!))
                                  converted (migration/migrate (get request "from") raw)]
                              (reset! download converted)
                              (reply! peer id (transfer/seal converted))))
        "restore_state" (let [raw (transfer/take-upload! upload (get request "seal") transfer/transfer-limit)
                              _ (when-not (= #{"id" "op" "seal"} (set (keys request))) (transfer/invalid!))
                              {:keys [source values]} (transfer/unbundle raw)
                              prepared (checkpoint/prepare-restore source values (excluded-names peer) true)]
                          (try (checkpoint/restore! guest history prepared)
                               (catch Throwable _
                                 (reset! closing {})
                                 (fail! "restore_failed" "Checkpoint replay failed. Start a fresh worker.")))
                          (reply! peer id nil)))
      (catch Exception e
        (send! peer {:id id :error (fault (or (:code (ex-data e)) "invalid_state")
                                          (if (:code (ex-data e)) (ex-message e) "Give a valid sealed transfer."))}
               (some? @closing))))))

(defn- start-eval!
  [{:keys [active frame-limit upload] :as peer} {:strs [id block source source_ref limits] :as request}]
  (let [sealed? (contains? request "source_ref")
        fields (set (keys request))
        ms (get limits "timeout_ms")]
    (cond
      @active (reject! peer id "worker_busy" "The worker already has an active block.")
      (not (and (= fields (conj #{"id" "op" "block" "limits"} (if sealed? "source_ref" "source")))
                (name? block) (map? limits) (valid-limits? limits 0)
                (or (not (contains? limits "timeout_ms")) (id? ms))
                (or sealed? (text-at-most? source max-source))))
      (do (when sealed? (reset! upload nil))
          (reject! peer id "invalid_request" "Give a block name, source and valid limits."))
      :else
      (try (let [text (if sealed? (transfer/utf8 (transfer/take-upload! upload source_ref transfer/source-limit)) source)
                 thread (daemon-thread "session-eval" #(evaluate! peer id text))]
             (reset! active {:id id :block block :output (output-buffer @frame-limit)
                             :deadline (when ms (+ (now-ms) (long ms))) :thread thread :calls (atom {}) :interruption (atom nil)})
             (.start thread))
           (catch Exception _
             (reject! peer id "invalid_source" "Give a valid sealed UTF-8 source transfer."))))))

(defn- request!
  [{:keys [active closing ready? frame-limit] :as peer}
   {:strs [id op role protocol_version limits call] :as request}]
  (let [keys? #(= (set (keys request)) %)
        limits? (and (map? limits) (valid-limits? limits 0))
        bad! #(reject! peer id "invalid_request" %)]
    (cond
      @closing (reject! peer id "worker_closing" "The session worker is closing.")
      (= op "hello")
      (let [limit (get limits "frame_bytes" max-frame)]
        (if (and (not @ready?) (= role "session") (= protocol_version 1) limits?
                 (keys? #{"op" "id" "protocol_version" "role" "limits"})
                 (integer? limit) (<= 4096 limit max-id))
          (do (reset! frame-limit (min limit max-frame))
              (reset! ready? true)
              (reply! peer id {:protocol_version 1 :capabilities ["bind_tools" "bind_data" "host_call" "session_context" "session_services" "eval_park" "chunked_session" "migrate_state"]}))
          (bad! "Start with a session protocol version 1 handshake.")))
      (not @ready?) (bad! "Send hello before a session request.")
      (#{"park_eval" "resume_eval"} op) (park-eval! peer request)
      (#{"bind_tools" "bind_data"} op) (bind! peer id op request)
      (#{"capture" "restore"} op) (state! peer id op request)
      (#{"capture_state" "state_chunk" "restore_state" "migrate_state"} op) (transfer-state! peer id op request)
      (= op "eval") (start-eval! peer request)
      (= op "cancel")
      (cond
        (not (and (keys? #{"op" "id" "call"}) (or (name? call) (id? call))))
        (bad! "Give the call ID to cancel.")
        (not= call (:block @active)) (reject! peer id "unknown_call" "The call is not active.")
        ;; Set the cancellation state under the same lock as the eval reply.
        :else (do (reply! peer id nil)
                  (interrupt! peer (fault "cancelled" "The block was cancelled.") nil)))
      (= op "stop")
      (if (keys? #{"op" "id"})
        (do (if @active
              (do (interrupt! peer (fault "stopped" "The session worker stopped.") id)
                  (finish-eval! peer @active nil))
              (reset! closing {:stop-id id}))
            (send! peer {:id id :value nil} true))
        (bad! "Send stop without additional fields."))
      :else (reject! peer id "unsupported" "The session worker does not support this operation."))))

(defn- dispatch!
  [{:keys [lock] :as peer} frame]
  (locking lock (request! peer frame)))

(defn- serve!
  [^String path]
  (with-open [socket (SocketChannel/open (UnixDomainSocketAddress/of path))
              in (BufferedInputStream. (Channels/newInputStream socket))]
    (let [lock (Object.)
          guest (create-ns 'vis.session)
          peer {:socket socket :guest guest :lock lock :active (atom nil) :closing (atom nil)
                :ready? (atom false) :frame-limit (atom max-frame) :outbox (ArrayBlockingQueue. 64)
                :tools (atom {}) :mcp (atom {}) :slots (atom {}) :pending (atom {}) :reverse-id (atom 0)
                :history (atom {:helpers [] :dependencies []})
                :upload (atom nil) :download (atom nil)
                :failure (atom nil)}
          writer (daemon-thread "session-writer" #(writer-loop! peer))]
      (binding [*ns* guest]
        (refer 'clojure.core)
        (alias 'vis 'vis))
      (services/install-sdk! (:tools peer) (:mcp peer) #(host-call! peer %1 %2 %3) sdk/fail!
                             (partial async-tool peer))
      (.start writer)
      (try (loop [last-id 0]
             (when-let [frame (read-frame! in @(:frame-limit peer))]
               (let [{:strs [id op]} frame]
                 (if (or (contains? frame "value") (contains? frame "error"))
                   (do (reverse-reply! peer frame) (recur last-id))
                   (do (when-not (and (id? id) (> id last-id) (name? op))
                         (fail! "invalid_frame" "Send a request with an increasing ID and an operation."))
                       (dispatch! peer frame)
                       (recur id))))))
           (catch IOException e (when (.isOpen socket) (throw e)))
           (finally
             (let [thread (locking lock
                            (when-let [call @(:active peer)]
                              (interrupt! peer (fault "host_closed" "The host connection closed.") nil)
                              (close-tool-calls! peer (:id call))
                              (reset! (:active peer) nil)
                              (:thread call)))]
               (.close socket)
               (.interrupt writer)
               (.join writer unwind-ms)
               (when thread (.join ^Thread thread unwind-ms)))))
      (when-let [error @(:failure peer)] (throw error)))))

(serve! (first *command-line-args*))
