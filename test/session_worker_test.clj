(ns session-worker-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]])
  (:import [java.io BufferedReader]
           [java.lang ProcessHandle]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]))

(defn- awaited!
  [task]
  (try (let [result (deref task 6000 ::timeout)]
         (when (= ::timeout result) (throw (ex-info "The fixture timed out." {})))
         result)
       (finally (future-cancel task))))

(defn- with-worker
  [test!]
  (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "vis-bb-"})
        path (str (fs/path dir "s"))
        root (str (fs/absolutize "src"))
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)]
    (try (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
           (.bind server (UnixDomainSocketAddress/of path))
           (let [worker (process/process [exe "--config" (str root "/bb.edn") "--classpath" root
                                          (str root "/session_worker.clj") path]
                                         {:dir (str dir) :out :string :err :string})]
             (try (with-open [socket (awaited! (future (.accept server)))
                              in (io/reader (Channels/newInputStream socket) :encoding "UTF-8")]
                    (test! {:socket socket :in in :worker worker :dir dir}))
                  (catch Throwable e
                    (when-let [exit (deref worker 50 nil)]
                      (binding [*out* *err*] (println (:err exit))))
                    (throw e))
                  (finally (process/destroy-tree worker)))))
         (finally (fs/delete-tree dir)))))

(defn- record!
  [definition frame]
  (when-let [path (System/getenv "VIS_SESSION_TEST_FRAMES")]
    (spit path (str (json/generate-string [definition frame]) "\n") :append true)))

(defn- send-bytes!
  [{:keys [^SocketChannel socket]} raw]
  (let [buffer (ByteBuffer/wrap raw)]
    (while (.hasRemaining buffer) (.write socket buffer))))

(defn- raw! [host text] (send-bytes! host (.getBytes ^String text StandardCharsets/UTF_8)))

(defn- request!
  [host frame]
  (when (#{"hello" "eval" "stop" "cancel" "bind_tools" "bind_data"} (:op frame))
    (record! (str (:op frame) "_request") frame))
  (raw! host (str (json/generate-string frame) "\n")))

(defn- next-frame!
  [{:keys [^BufferedReader in]}]
  (when-let [line (awaited! (future (.readLine in)))]
    (let [{:keys [event op error value] :as frame} (json/parse-string-strict line true)]
      (record! (cond event "output_event" op "host_call_request" error "error" :else "reply") frame)
      (when (map? value)
        (cond (contains? value :settled) (record! "eval_result" value)
              (contains? value :protocol_version) (record! "hello_result" value)))
      frame)))

(defn- hello!
  ([host] (hello! host {}))
  ([host limits]
   (request! host {:id 1 :op "hello" :role "session" :protocol_version 1 :limits limits})
   (expect (= {:id 1 :value {:protocol_version 1 :capabilities ["bind_tools" "bind_data" "host_call" "session_context"]}} (next-frame! host)))))

(defn- eval!
  ([host id source] (eval! host id source {}))
  ([host id source limits]
   (request! host {:id id :op "eval" :block (str "block-" id) :source source :limits limits})))

(defn- eval-result!
  [host]
  (loop [events []]
    (let [frame (next-frame! host)]
      (if (:event frame) (recur (conj events frame)) [events frame]))))

(defn- output [id data] {:event "output" :stream "stdout" :block (str "block-" id) :data data})

(defn- exit!
  [{:keys [worker]}]
  (let [result (awaited! (future @worker))]
    (expect (zero? (:exit result)))))

(defn- stop!
  [host id]
  (request! host {:id id :op "stop"})
  (expect (= {:id id :value nil} (next-frame! host)))
  (expect (nil? (next-frame! host)))
  (exit! host))

(defn- host-reply!
  [host frame]
  (record! (if (:error frame) "error" "reply") frame)
  (request! host frame))

(def ^:private echo-tool
  {:tool "fixture.reflect_value" :summary "Return the value."
   :contract {:parameters [{:name "value" :required true}
                           {:name "with_note" :kind "keyword_only" :aliases ["note"]}]}})

(defn- bind-tools!
  [host id add remove]
  (request! host {:id id :op "bind_tools" :add add :remove remove})
  (expect (= {:id id :value nil} (next-frame! host))))

(defn- host-call
  [id block payload]
  {:id id :op "host_call" :call (str "block-" block) :service (:tool echo-tool) :payload payload})

(defdescribe session-bindings
  (it "uses the bound ID and sends named arguments; keeps local SDK names"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "[(fixture/reflect-value 7 {:note \"yes\"}) (:doc (meta #'fixture/reflect-value)) (vis/gather (constantly 42))]")
          (expect (= (host-call 1 3 {:value 7 :with_note "yes"}) (next-frame! host)))
          (host-reply! host {:id 1 :value {"ok" true}})
          (expect (= [{:ok true} "Return the value." [42]] (get-in (next-frame! host) [:value :value])))
          (eval! host 4 "(fixture/reflect-value {:value 7 :with-note \"yes\"})")
          (expect (= (host-call 2 4 {:value 7 :with_note "yes"}) (next-frame! host)))
          (host-reply! host {:id 2 :value false})
          (expect (= false (get-in (next-frame! host) [:value :value])))
          (eval! host 5 "(fixture/reflect-value 1 {:value 2})")
          (expect (= "invalid_arguments" (get-in (next-frame! host) [:value :error :code])))
          (stop! host 6))))

  (it "gives the guest a typed host fault, with its optional data"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (let [error {:code "tool_failed" :message "The fixture failed." :data {:reason "fixture"}}]
            (eval! host 3 (str "(try (fixture/reflect-value 1) (catch clojure.lang.ExceptionInfo e "
                               "[(:code (ex-data e)) (ex-message e) (get (:data (ex-data e)) \"reason\")]))"))
            (expect (= (host-call 1 3 {:value 1}) (next-frame! host)))
            (host-reply! host {:id 1 :error error})
            (expect (= ["tool_failed" "The fixture failed." "fixture"] (get-in (next-frame! host) [:value :value])))
            (eval! host 4 "(fixture/reflect-value 2)")
            (expect (= (host-call 2 4 {:value 2}) (next-frame! host)))
            (host-reply! host {:id 2 :error error})
            (expect (= error (get-in (next-frame! host) [:value :error]))))
          (stop! host 5))))

  (it "unmaps removed names and refuses captured references even after rebind"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(def saved fixture/reflect-value) nil")
          (expect (true? (get-in (next-frame! host) [:value :settled])))
          (bind-tools! host 4 [] [(:tool echo-tool)])
          (eval! host 5 "(some? (ns-resolve 'fixture 'reflect-value))")
          (expect (= false (get-in (next-frame! host) [:value :value])))
          (eval! host 6 "(saved 7)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (bind-tools! host 7 [echo-tool] [])
          (eval! host 8 "(saved 7)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (eval! host 9 "(fixture/reflect-value 7)")
          (expect (= (host-call 1 9 {:value 7}) (next-frame! host)))
          (host-reply! host {:id 1 :value "new"})
          (expect (= "new" (get-in (next-frame! host) [:value :value])))
          (stop! host 10))))

  (it "does not apply removals when an addition conflicts with a local name"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (request! host {:id 3 :op "bind_tools" :add [(assoc echo-tool :tool "vis/gather")]
                          :remove [(:tool echo-tool)]})
          (expect (= "invalid_binding" (get-in (next-frame! host) [:error :code])))
          (eval! host 4 "(fixture/reflect-value 7)")
          (expect (= (host-call 1 4 {:value 7}) (next-frame! host)))
          (host-reply! host {:id 1 :value true})
          (expect (true? (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "sets data slots and refreshes the session view for the next block"
      (with-worker
        (fn [host]
          (hello! host)
          (request! host {:id 2 :op "bind_data" :slots {"value" 7 "session_context" {:session {:id "first"}
                                                                                     :filesystem_roots [{:name "work" :path "/work"}]}}})
          (expect (= {:id 2 :value nil} (next-frame! host)))
          (eval! host 3 "[value (get vis/session \"id\") (:work vis/roots)]")
          (expect (= [7 "first" "/work"] (get-in (next-frame! host) [:value :value])))
          (request! host {:id 4 :op "bind_data" :slots {"session_context" nil}})
          (expect (= {:id 4 :value nil} (next-frame! host)))
          (eval! host 5 "(defn twice [n] (* 2 n)) [value vis/session vis/roots (vis/defs) (vis/defs 'twice)]")
          (expect (= [7 nil {} [{:name "twice" :kind "helper"}] "(defn twice [n] (* 2 n))"]
                     (get-in (next-frame! host) [:value :value])))
          (stop! host 6)))))

(defdescribe session-host-calls
  (it "routes parallel replies by ID, even when they arrive in reverse order"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(vis/gather #(fixture/reflect-value 7) #(fixture/reflect-value 8))")
          (let [first (next-frame! host)
                second (next-frame! host)]
            (expect (= [1 2] (mapv :id [first second])))
            (expect (= #{7 8} (set (map #(get-in % [:payload :value]) [first second]))))
            (doseq [{:keys [id payload]} [second first]]
              (host-reply! host {:id id :value (* 10 (:value payload))})))
          (expect (= [70 80] (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "caps pending calls and accepts new calls when replies free a slot"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 (str "(let [done (promise) calls (mapv (fn [i] (future "
                             "(try (fixture/reflect-value i) (catch clojure.lang.ExceptionInfo e "
                             "(deliver done (:code (ex-data e))))))) (range 17))] "
                             "(println @done) (run! deref calls) (fixture/reflect-value 42))"))
          (let [frames (mapv (fn [_] (next-frame! host)) (range 16))]
            (expect (= (vec (range 1 17)) (mapv :id frames)))
            (expect (= (output 3 "pending_limit\n") (next-frame! host)))
            (doseq [{:keys [id]} frames] (host-reply! host {:id id :value nil})))
          (expect (= (host-call 17 3 {:value 42}) (next-frame! host)))
          (host-reply! host {:id 17 :value 42})
          (expect (= 42 (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "refuses an oversized call locally without using a reverse ID"
      (with-worker
        (fn [host]
          (hello! host {:frame_bytes 4096})
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(fixture/reflect-value (apply str (repeat 4096 \"a\")))")
          (expect (= "frame_limit" (get-in (next-frame! host) [:value :error :code])))
          (eval! host 4 "(fixture/reflect-value 7)")
          (expect (= (host-call 1 4 {:value 7}) (next-frame! host)))
          (host-reply! host {:id 1 :value 7})
          (expect (= 7 (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "does not let a previous block's future call a tool in a later block"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 (str "(def gate (promise)) (def delayed (future @gate "
                             "(try (fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
                             "(:code (ex-data e)))))) nil"))
          (expect (true? (get-in (next-frame! host) [:value :settled])))
          (eval! host 4 "(deliver gate true) @delayed")
          (expect (= "no_active_block" (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "ignores a late reply after draining an unawaited call at block end"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 (str "(def waiting (future (try (fixture/reflect-value 1) "
                             "(catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))) "
                             "(fixture/reflect-value 2)"))
          (let [calls (into {} (repeatedly 2 #(let [call (next-frame! host)]
                                                [(get-in call [:payload :value]) (:id call)])))]
            (host-reply! host {:id (calls 2) :value "done"})
            (expect (= "done" (get-in (next-frame! host) [:value :value])))
            (host-reply! host {:id (calls 1) :value "late"}))
          (eval! host 4 "@waiting")
          (expect (= "no_active_block" (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "drains typed faults when the host cancels or stops with a call pending"
      (doseq [[op code] [["cancel" "cancelled"] ["stop" "stopped"]]]
        (with-worker
          (fn [host]
            (hello! host)
            (bind-tools! host 2 [echo-tool] [])
            (eval! host 3 (str "(try (fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
                               "(println (:code (ex-data e)))))"))
            (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
            (request! host (cond-> {:id 4 :op op} (= "cancel" op) (assoc :call "block-3")))
            (when (= "cancel" op) (expect (= {:id 4 :value nil} (next-frame! host))))
            (let [[_ reply] (eval-result! host)]
              (expect (= code (get-in reply [:value :error :code])))
              (expect (= false (get-in reply [:value :settled])))
              (when (= "cancel" op) (expect (= "cancelled\n" (get-in reply [:value :stdout])))))
            (when (= "stop" op) (expect (= {:id 4 :value nil} (next-frame! host))))
            (expect (nil? (next-frame! host)))
            (exit! host)))))

  (it "releases a waiting guest with a typed fault before exit on host EOF"
      (with-worker
        (fn [{:keys [^SocketChannel socket] :as host}]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 (str "(try (fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
                             "(spit \"host-fault\" (:code (ex-data e)))))"))
          (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
          (.close socket)
          (exit! host)
          (expect (= "host_closed" (slurp (fs/file (:dir host) "host-fault"))))))))

(defdescribe session-evaluation
  (it "reads each form after evaluation of the previous form and keeps definitions"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(require '[clojure.string :as text]) (def saved ::text/name) saved")
          (expect (= {:id 2 :value {:stdout "" :settled true :value "clojure.string/name"}}
                     (next-frame! host)))
          (eval! host 3 "{:items [saved 3 true nil] :empty (read-line)}")
          (expect (= {:id 3 :value {:stdout "" :settled true
                                    :value {:items ["clojure.string/name" 3 true nil] :empty nil}}}
                     (next-frame! host)))
          (stop! host 4))))

  (it "reports errors with output and can read another block"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(print \"before\") (binding [*out* *err*] (print \" error\")) (throw (Exception. \"failure\"))")
          (let [[events reply] (eval-result! host)]
            (expect (= "before error" (apply str (map :data events))))
            (expect (= {:id 2 :value {:stdout "before error" :settled true
                                      :error {:code "eval_error" :message "failure"}}} reply)))
          (eval! host 3 "#=(+ 1 2)")
          (expect (= "eval_error" (get-in (next-frame! host) [:value :error :code])))
          (eval! host 4 "(+ 20 22)")
          (expect (= {:id 4 :value {:stdout "" :settled true :value 42}} (next-frame! host)))
          (stop! host 5))))

  (it "emits output before a wait and keeps Unicode across writes and chunks"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 (str "(print \"start\") (Thread/sleep 600) "
                             "(print (apply str (repeat 4095 \"a\"))) "
                             "(.write *out* (int 0xD83D)) (.write *out* (int 0xDE42)) (print \"é\") :done"))
          (expect (= (output 2 "start") (next-frame! host)))
          (let [[events result] (eval-result! host)
                prefix (apply str (repeat 4095 "a"))]
            (expect (= (str prefix "🙂é") (apply str (map :data events))))
            (expect (< 1 (count events)))
            (expect (every? #(= (output 2 (:data %)) %) events))
            (expect (= {:id 2 :value {:stdout (str "start" prefix "🙂é") :settled true :value "done"}}
                       result)))
          (stop! host 3))))

  (it "caps the merged output without cutting a UTF-8 character"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(print \"a\") (print (apply str (repeat 20000 \"🙂\"))) nil")
          (let [[events result] (eval-result! host)
                stdout (str "a" (apply str (repeat 16383 "🙂")))]
            (expect (= stdout (apply str (map :data events))))
            (expect (= stdout (get-in result [:value :stdout])))
            (expect (every? #(<= (alength (.getBytes ^String (:data %) "UTF-8")) 4096) events)))
          (stop! host 3)))))

(defdescribe session-control
  (it "rejects another eval and a stale cancellation; cancels the active wait and retires"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(print \"waiting\") (Thread/sleep 60000) :never")
          (expect (= (output 2 "waiting") (next-frame! host)))
          (eval! host 3 "42")
          (expect (= "worker_busy" (get-in (next-frame! host) [:error :code])))
          (request! host {:id 4 :op "cancel" :call "old-block"})
          (expect (= "unknown_call" (get-in (next-frame! host) [:error :code])))
          (request! host {:id 5 :op "cancel" :call "block-2"})
          (expect (= {:id 5 :value nil} (next-frame! host)))
          (expect (= {:id 2 :value {:stdout "waiting" :settled false
                                    :error {:code "cancelled" :message "The block was cancelled."}}}
                     (next-frame! host)))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "retires an eval that catches interruption and goes back to sleep"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 (str "(print \"waiting\") (try (Thread/sleep 60000) "
                             "(catch InterruptedException _ (Thread/sleep 60000)))"))
          (expect (= (output 2 "waiting") (next-frame! host)))
          (request! host {:id 3 :op "cancel" :call "block-2"})
          (expect (= {:id 3 :value nil} (next-frame! host)))
          (expect (= false (get-in (next-frame! host) [:value :settled])))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "ends a block at its time limit"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(Thread/sleep 60000)" {:timeout_ms 100})
          (let [{:keys [id value]} (next-frame! host)]
            (expect (= 2 id))
            (expect (= false (:settled value)))
            (expect (= "timeout" (get-in value [:error :code]))))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "stops while running a block"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(print \"working\") (Thread/sleep 60000)")
          (expect (= (output 2 "working") (next-frame! host)))
          (request! host {:id 3 :op "stop"})
          (expect (= "stopped" (get-in (next-frame! host) [:value :error :code])))
          (expect (= {:id 3 :value nil} (next-frame! host)))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "ends a running block when the host closes the socket"
      (with-worker
        (fn [{:keys [^SocketChannel socket] :as host}]
          (hello! host)
          (eval! host 2 "(print \"working\") (Thread/sleep 60000)")
          (expect (= (output 2 "working") (next-frame! host)))
          (.close socket)
          (exit! host)))))

(defdescribe session-frames
  (it "gives a typed fault for an unknown operation and retains the connection"
      (with-worker
        (fn [host]
          (hello! host)
          (request! host {:id 2 :op "other"})
          (expect (= {:id 2 :error {:code "unsupported" :message "The session worker does not support this operation."}}
                     (next-frame! host)))
          (stop! host 3))))

  (it "closes on malformed input and a repeated request ID"
      (doseq [text ["{\n" "{} {}\n" "null\n" "{\"id\":1,\"op\":\"stop\"}\n"]]
        (with-worker
          (fn [{:keys [worker] :as host}]
            (hello! host)
            (raw! host text)
            (expect (nil? (next-frame! host)))
            (expect (not (zero? (:exit (awaited! (future @worker))))))))))

  (it "rejects a line with invalid UTF-8"
      (with-worker
        (fn [{:keys [worker] :as host}]
          (hello! host)
          (send-bytes! host (byte-array [(unchecked-byte 0xc3) 10]))
          (expect (nil? (next-frame! host)))
          (expect (not (zero? (:exit (awaited! (future @worker)))))))))

  (it "rejects a frame over the negotiated byte limit before its line feed"
      (with-worker
        (fn [{:keys [worker] :as host}]
          (hello! host {:frame_bytes 4096})
          (raw! host (apply str (repeat 2049 "é")))
          (expect (nil? (next-frame! host)))
          (expect (str/includes? (:err (awaited! (future @worker))) "The frame exceeds the byte limit."))))))
