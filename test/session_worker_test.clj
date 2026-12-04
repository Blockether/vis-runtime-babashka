(ns session-worker-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]])
  (:import [java.io BufferedReader]
           [java.lang ProcessHandle]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(defn- awaited!
  [task]
  (try (let [result (deref task 6000 ::timeout)]
         (when (= ::timeout result) (throw (ex-info "The fixture timed out." {})))
         result)
       (finally (future-cancel task))))

(defn- with-peer
  [role test!]
  (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "vis-bb-"})
        path (str (fs/path dir "s"))
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
        root (if (= role :session)
               (or (System/getenv "VIS_SESSION_TEST_PACKAGE") (str (fs/absolutize "src")))
               (str (fs/parent exe)))
        file (case role :legacy "worker.clj" :extension "extension_worker.clj" :session "session_worker.clj")
        argv [exe "--config" (str root "/bb.edn") "--classpath" root (str root "/" file) path]]
    (try (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
           (.bind server (UnixDomainSocketAddress/of path))
           (let [worker (process/process (cond-> argv (= role :legacy) (conj "fixture"))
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

(defn- with-worker [test!] (with-peer :session test!))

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
  (when (#{"hello" "eval" "stop" "cancel" "bind_tools" "bind_data" "capture" "restore"} (:op frame))
    (record! (str (:op frame) "_request") frame))
  (raw! host (str (json/generate-string frame) "\n")))

(defn- next-frame!
  [{:keys [^BufferedReader in]}]
  (when-let [line (awaited! (future (.readLine in)))]
    (let [{:keys [event op error value] :as frame} (json/parse-string-strict line true)]
      (record! (cond event "output_event" op "host_call_request" error "error" :else "reply")
               (if (and (map? value) (contains? value :inventory)) (assoc frame :value nil) frame))
      (when (map? value)
        (cond (contains? value :settled) (record! "eval_result" value)
              (contains? value :protocol_version) (record! "hello_result" value)
              (contains? value :inventory) (record! "capture_result" value)))
      frame)))

(defn- hello!
  ([host] (hello! host {}))
  ([host limits]
   (request! host {:id 1 :op "hello" :role "session" :protocol_version 1 :limits limits})
   (expect (= {:id 1 :value {:protocol_version 1 :capabilities ["bind_tools" "bind_data" "host_call" "session_context" "session_services"]}} (next-frame! host)))))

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

(defdescribe extension-host-calls
  (it "distinguishes a null service value from a missing reply field"
      (with-peer :extension
        (fn [{:keys [dir] :as host}]
          (spit (fs/file dir "fixture.clj")
                "(ns fixture (:require [vis.extension :as vis])) (defn probe [] (vis/state-dir))")
          (request! host {:id 1 :op "hello" :role "extension" :protocol_version 1 :limits {}})
          (expect (= {:id 1 :value {:protocol_version 1 :capabilities []}} (next-frame! host)))
          (request! host {:id 2 :op "bind" :package_dir (str dir) :implementation "fixture.clj#fixture"
                          :declaration {:tools [{:id "probe" :parameters []}]}})
          (expect (= {:id 2 :value {:bound ["probe"]}} (next-frame! host)))
          (doseq [[id call reply result] [[3 "probe-3" {:id 1 :value nil} {:id 3 :value nil}]
                                          [4 "probe-4" {:id 2} {:id 4 :error {:code "invalid_reply"
                                                                              :message "Send a valid service reply."}}]]]
            (request! host {:id id :op "call" :call call :target "probe" :kind "tool" :arguments {}})
            (expect (= {:id (:id reply) :op "host_call" :call call :service "state-dir" :payload nil}
                       (next-frame! host)))
            (if (contains? reply :value) (host-reply! host reply) (request! host reply))
            (expect (= result (next-frame! host))))
          (stop! host 5)))))

(defdescribe session-host-calls
  (it "accepts a null host value and closes on an ID-only host reply"
      (with-worker
        (fn [{:keys [worker] :as host}]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(nil? (fixture/reflect-value 7))")
          (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
          (host-reply! host {:id 1 :value nil})
          (expect (= {:id 3 :value {:stdout "" :settled true :value true}} (next-frame! host)))
          (eval! host 4 "(fixture/reflect-value 7)")
          (expect (= (host-call 2 4 {:value 7}) (next-frame! host)))
          (request! host {:id 2})
          (expect (nil? (next-frame! host)))
          (let [{:keys [exit err]} (awaited! (future @worker))]
            (expect (not (zero? exit)))
            (expect (str/includes? err "Send a request with an increasing ID and an operation."))))))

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
            (expect (= {:id 2 :value {:stdout "before error" :settled false
                                      :error {:code "eval_error" :message "failure"}}} reply)))
          (eval! host 3 "#=(+ 1 2)")
          (let [{:keys [error settled]} (:value (next-frame! host))]
            (expect (= "eval_error" (:code error)))
            (expect (false? settled)))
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

(defn- state-request!
  [host frame]
  (request! host frame)
  (let [reply (next-frame! host)]
    (expect (= (:id frame) (:id reply)))
    reply))

(defn- capture! [host id] (:value (state-request! host {:id id :op "capture"})))

(defn- restore! [host id state]
  (state-request! host (assoc (select-keys state [:source :values]) :id id :op "restore")))

(defn- encode-text [^String text] (.encodeToString (Base64/getEncoder) (.getBytes text StandardCharsets/UTF_8)))

(defn- decode-text [^String text] (String. (.decode (Base64/getDecoder) text) StandardCharsets/UTF_8))

(defn- guest-block! [host id source]
  (eval! host id source)
  (let [{:keys [error value settled]} (:value (second (eval-result! host)))]
    (expect (true? settled))
    (expect (nil? error))
    value))

(defn- legacy-request!
  [{:keys [^BufferedReader in] :as host} id op code]
  (raw! host (str (json/generate-string {:id id :op op :session "fixture" :code code}) "\n"))
  (let [{:keys [error value] :as reply} (json/parse-string-strict (awaited! (future (.readLine in))) true)]
    (expect (= id (:id reply)))
    (expect (nil? error))
    value))

(defn- legacy-hello!
  [host]
  (expect (= {:protocol 3 :sdk 2 :capture_codec "json"}
             (select-keys (legacy-request! host 1 "install_runtime" nil) [:protocol :sdk :capture_codec])))
  ;; The packaged legacy SDK is loaded by worker.clj. The bootstrap is only an acknowledgement here.
  (expect (nil? (legacy-request! host 2 "install_sdk" {:source "nil"}))))

(defn- portable-values [state] (update state :values #(update-vals % (fn [s] (json/parse-string-strict (decode-text s) true)))))

(def ^:private checkpoint-cases
  [{:fixture "legacy-helpers.json"
    :setup (str "(require '[clojure.string :as s]) (require '[clojure.string :as s])"
                " (declare present) (def z 6) (defn late [] 0)"
                " (defn present [n] (s/upper-case (str (* z n))))"
                " (defn late [] (present 7)) (def discard (constantly nil)) nil")
    :recover "(late)" :expected "42"}
   {:fixture "legacy-values.json"
    :setup (str "(def tagged [nil true -7 9007199254740992 4N 2/3 1.50M -0.0 :a/b 'x/y \\x"
                " #uuid \"00112233-4455-6677-8899-aabbccddeeff\" #inst \"2000-01-01\""
                " {:x (list 1 2)} #{:only} (with-meta [1] {:doc \"yes\"}) \"é/😀\\u001b\\\\uABCD\"])"
                " (def no-nan ##NaN) (def no-regex #\"x\") (def no-seq (range 3))"
                " (defn rx [] #\"a+\") nil")
    :recover "[(= 2/3 (nth tagged 5)) (= {:doc \"yes\"} (meta (nth tagged 15))) (re-matches (rx) \"aaa\")]"
    :expected [true true "aaa"]}])

;; Record the protocol 3 payload and the value blobs as stored by Vis.
(defn- fixture-state
  [fixture]
  (json/parse-string-strict (slurp (fs/file "test" "fixtures" fixture)) true))

(defdescribe checkpoint-compatibility
  (it "exchanges checkpoints with the packaged protocol 3 worker in both directions"
      (doseq [{:keys [fixture setup recover expected]} checkpoint-cases]
        (let [expected-state (fixture-state fixture)
              legacy (with-peer :legacy
                       (fn [host]
                         (legacy-hello! host)
                         (expect (= {:stdout ""} (legacy-request! host 3 "run_block" setup)))
                         (legacy-request! host 4 "capture" nil)))
              new (with-worker
                    (fn [host]
                      (hello! host)
                      (guest-block! host 2 setup)
                      (let [state (capture! host 3)]
                        (stop! host 4)
                        state)))]
          (expect (= (:legacy expected-state) (update legacy :values #(update-vals % json/generate-string))))
          (expect (= (:state expected-state) new))
          (expect (= legacy (portable-values new)))
          (with-worker
            (fn [host]
              (hello! host)
              (expect (= {:id 2 :value nil} (restore! host 2 (assoc (:state expected-state) :source (:source legacy)))))
              (expect (= expected (guest-block! host 3 recover)))
              (expect (= expected (guest-block! host 4 recover)))
              (expect (= (select-keys new [:source :values]) (select-keys (capture! host 5) [:source :values])))
              (stop! host 6)))
          (with-peer :legacy
            (fn [host]
              (legacy-hello! host)
              (expect (nil? (legacy-request! host 3 "restore" (select-keys (portable-values new) [:source :values]))))
              (expect (= {:stdout (str (pr-str expected) "\n")}
                         (legacy-request! host 4 "run_block" (str "(prn " recover ")"))))
              (expect (= (select-keys legacy [:source :values])
                         (select-keys (legacy-request! host 5 "capture" nil) [:source :values])))))))))

(defdescribe checkpoint-state
  (it "keeps bound slots and SDK names out of capture and does not restore over slots"
      (with-worker
        (fn [host]
          (hello! host)
          (expect (= {:id 2 :value nil} (state-request! host {:id 2 :op "bind_data" :slots {"slot" "host"}})))
          (bind-tools! host 3 [echo-tool] [])
          (guest-block! host 4 "(defn lookup [] slot) (def ordinary 7) nil")
          (let [state (capture! host 5)
                source (:source state)]
            (expect (= {:lookup "helper" :ordinary "value"} (:inventory state)))
            (expect (= {:ordinary (encode-text "7")} (:values state)))
            (expect (= {} (:omissions state)))
            (expect (= {:id 6 :value nil}
                       (restore! host 6 {:values {"slot" (encode-text "\"old\"")}
                                         :source (str/replace source "lookup" "slot")})))
            (expect (= "host" (guest-block! host 7 "(lookup)")))
            (expect (= state (capture! host 8))))
          (stop! host 9))))

  (it "rejects malformed restore data before installing any of it and stays usable"
      (with-worker
        (fn [host]
          (hello! host)
          (doseq [[idx state] (map-indexed vector [{:values {:a (encode-text "5") :b "A=="}}
                                                   {:values {:a (encode-text "5") :b (encode-text "1 2")}}
                                                   {:values {:a (encode-text "5") :b (encode-text "{\"type\":\"character\",\"value\":\"\"}")}}
                                                   {:values {:a (encode-text "5")} :source "{\"forms\":[true]}"}])]
            (expect (= "invalid_state" (get-in (restore! host (+ 2 idx) state) [:error :code]))))
          (expect (= {} (:values (capture! host 6))))
          (expect (= {:id 7 :value nil} (restore! host 7 {:values {:a (encode-text "null")}})))
          (expect (= {:a (encode-text "null")} (:values (capture! host 8))))
          (stop! host 9))))

  (it "retires a worker when checked source fails during replay"
      (with-worker
        (fn [host]
          (hello! host)
          (guest-block! host 2 "(def a 5) (defn uses-a [] a) nil")
          (let [state (capture! host 3)]
            (expect (= "restore_failed" (get-in (restore! host 4 (update state :source str/replace "\"a\"" "\"missing-name\"")) [:error :code]))))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "refuses capture and restore while an eval is active without changing cancellation order"
      (with-worker
        (fn [host]
          (hello! host)
          (eval! host 2 "(println \"ready\") (Thread/sleep 60000)")
          (expect (= (output 2 "ready\n") (next-frame! host)))
          (expect (= "worker_busy" (get-in (state-request! host {:id 3 :op "capture"}) [:error :code])))
          (expect (= "worker_busy" (get-in (restore! host 4 {:values {}}) [:error :code])))
          (request! host {:id 5 :op "cancel" :call "block-2"})
          (expect (= {:id 5 :value nil} (next-frame! host)))
          (expect (= false (get-in (next-frame! host) [:value :settled])))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "reports oversized state instead of emitting a partial capture or installing a partial restore"
      (with-worker
        (fn [host]
          (hello! host {:frame_bytes 4096})
          (guest-block! host 2 "(def a (.repeat \"x\" 3100)) nil")
          (expect (= "frame_limit" (get-in (state-request! host {:id 3 :op "capture"}) [:error :code])))
          (expect (= 3100 (guest-block! host 4 "(count a)")))
          (stop! host 5)))
      (with-worker
        (fn [host]
          (hello! host)
          ;; These requests intentionally exceed field bounds. Do not record them as schema fixtures.
          (doseq [[id field value code] [[2 :source (.repeat "x" 1048577) "source_limit"]
                                         [3 :values {:x (.repeat "A" 16777220)} "value_limit"]
                                         [4 :values (into {} (map #(vector (str "x" %) "MA==")) (range 1025)) "entry_limit"]]]
            (raw! host (str (json/generate-string (assoc {:op "restore" :id id :values {}} field value)) "\n"))
            (expect (= code (get-in (next-frame! host) [:error :code]))))
          (expect (= {} (:values (capture! host 5))))
          (guest-block! host 6 "(def a (.repeat \"x\" 12582912)) nil")
          (expect (= "value_limit" (get-in (state-request! host {:id 7 :op "capture"}) [:error :code])))
          (guest-block! host 8 "(ns-unmap *ns* 'a) (dotimes [n 1025] (intern *ns* (symbol (str \"v\" n)) n)) nil")
          (expect (= "entry_limit" (get-in (state-request! host {:id 9 :op "capture"}) [:error :code])))
          (stop! host 10)))))

(def ^:private file-tools
  (mapv (fn [[id required optional summary]]
          {:tool (str "session." id)
           :summary summary
           :contract {:parameters (into (mapv #(hash-map :name % :required true) required)
                                        (map #(hash-map :name % :required false)) optional)}})
        [["ls" [] ["paths" "options"] "List paths."]
         ["grep" [] ["query" "paths" "include" "exclude" "is_regex" "context" "limit" "offset"
                     "is_hidden" "is_ignored" "is_files_only"] "Find files or lines."]
         ["show" ["path"] ["start" "end" "limit"] "Read lines."]
         ["edit" ["path" "old"] ["new"] "Replace text."]
         ["page" ["request"] [] "Read an admitted page."]
         ["doc" ["facts" "target"] ["live"] "Read help."]
         ["apropos" ["facts" "pattern"] [] "Find help."]]))

(defn- service-call [id block service payload]
  {:id id :op "host_call" :call (str "block-" block) :service service :payload payload})

(defn- page-reply [text offset token data]
  {:__vis_page__ {:text text :next_offset offset :data data
                  :next (when offset {:door "page_next" :token token})
                  :all {:door "page_all" :token token}}})

(defn- check-service! [host id block service payload value]
  (expect (= (service-call id block service payload) (next-frame! host)))
  (host-reply! host {:id id :value value}))

(defdescribe session-files
  (it "uses the file doors and keeps page and edit result shapes"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (eval! host 3 (str "(let [listing (vis/ls [\"src\" {:path \"docs\" :depth 2}] {:limit 1}) "
                             "hits (vis/grep {:query \"two\" :path [\"src\"] :context-lines 0 :limit 1}) "
                             "lines (vis/show \"src/rows.txt\" {:start 2 :limit 1}) "
                             "preview (vis/edit \"src/rows.txt\" [[\"two\" \"changed\"]])] "
                             "[(str listing) (:next-offset listing) (:is-capped hits) (pr-str hits) "
                             "(str lines) (get lines \"footer\") preview])"))
          (check-service! host 1 3 "session.ls" {:paths ["src" {:path "docs" :depth 2}] :options {:limit 1}}
                          (page-reply "src/\n  rows.txt" [1 0] "ls-token" {}))
          (check-service! host 2 3 "session.grep" {:query "two" :paths ["src"] :context 0 :limit 1}
                          (page-reply "src/rows.txt  (2)\n2│ two" 1 "grep-token" {}))
          (check-service! host 3 3 "session.show" {:path "src/rows.txt" :start 2 :limit 1}
                          (page-reply "src/rows.txt  2-2 of 3\n2│ two" 3 "show-token" {:footer "More lines remain."}))
          (check-service! host 4 3 "session.edit" {:path "src/rows.txt" :old [["two" "changed"]]}
                          {:__vis_print__ nil :value "2│ changed"})
          (expect (= ["src/\n  rows.txt" [1 0] true "src/rows.txt  (2)\n2│ two"
                      "src/rows.txt  2-2 of 3\n2│ two" "More lines remain." "2│ changed"]
                     (get-in (next-frame! host) [:value :value])))
          (eval! host 4 "(vis/ls \"src\" {:as-paths true})")
          (check-service! host 5 4 "session.ls" {:paths "src" :options {:as_paths true}} ["src/rows.txt"])
          (expect (= ["src/rows.txt"] (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "passes only sealed requests for next, pages, and all, and preserves their results"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (eval! host 3 "(def first-page (vis/show \"rows.txt\" 1 nil {:limit 1})) nil")
          (check-service! host 1 3 "session.show" {:path "rows.txt" :start 1 :end nil :limit 1}
                          (page-reply "1│ one" 2 "first-token" {}))
          (expect (= {:id 3 :value {:stdout "" :settled true :value nil}} (next-frame! host)))
          (eval! host 4 (str "(let [tail (vis/next-page first-page)] "
                             "[(str tail) (vis/next-page tail) (:is-capped tail) "
                             "(mapv str (vis/pages first-page)) (mapv str (vis/pages first-page 2)) "
                             "(vis/pages first-page 0) (vis/all first-page) (vis/all first-page nil)])"))
          (let [tail (page-reply "2│ two" nil "tail-token" {})]
            (doseq [[id door args reply]
                    [[2 "page_next" {} tail]
                     [3 "page_pages" {} [tail]]
                     [4 "page_pages" {:max_pages 2} [tail]]
                     [5 "page_pages" {:max_pages 0} []]
                     [6 "page_all" {} "1│ one\n2│ two"]
                     [7 "page_all" {:max_pages nil} "1│ one\n2│ two"]]]
              (check-service! host id 4 "session.page" {:request (merge {:door door :token "first-token"} args)} reply)))
          (expect (= ["2│ two" nil false ["1│ one" "2│ two"] ["1│ one" "2│ two"] [] "1│ one\n2│ two" "1│ one\n2│ two"]
                     (get-in (next-frame! host) [:value :value])))
          (let [page (some #(when (= "session.page" (:tool %)) %) file-tools)]
            (bind-tools! host 5 [page] ["session.page"]))
          (eval! host 6 "(vis/next-page first-page)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (stop! host 7))))

  (it "keeps typed file faults and does not treat root facts as grants"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (request! host {:id 3 :op "bind_data" :slots {"session_context" {:session {:id "fixture"}
                                                                           :filesystem_roots [{:name "refs" :path "/refs" :mode "read-only"}]}}})
          (expect (= {:id 3 :value nil} (next-frame! host)))
          (eval! host 4 (str "(try (vis/edit (str (:refs vis/roots) \"/closed.txt\") \"old\" \"new\") "
                             "(catch clojure.lang.ExceptionInfo e [(get vis/session \"id\") (:code (ex-data e)) "
                             "(:file/error-type (ex-data e)) (ex-message e)]))"))
          (check-service! host 1 4 "session.edit" {:path "/refs/closed.txt" :old "old" :new "new"}
                          {:__vis_file_error__ {:kind "PermissionError" :message "The path is not open for writes."}})
          (expect (= ["fixture" "PermissionError" "PermissionError" "The path is not open for writes."]
                     (get-in (next-frame! host) [:value :value])))
          (eval! host 5 "(vis/show \"missing.txt\")")
          (check-service! host 2 5 "session.show" {:path "missing.txt"}
                          {:__vis_file_error__ {:kind "FileNotFoundError" :message "The file is missing."}})
          (expect (= {:code "FileNotFoundError" :message "The file is missing."}
                     (get-in (next-frame! host) [:value :error])))
          (stop! host 6)))))

(defdescribe session-catalog
  (it "uses current bindings for contracts and help, and keeps discovery display data"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (conj file-tools echo-tool) [])
          (eval! host 3 (str "(def saved-doc vis/doc) "
                             "(let [rows (vis/apropos #\"reflect\")] "
                             "[(boolean (some #{'fixture/reflect-value} (vis/tools))) "
                             "(symbol? (first (vis/tools))) "
                             "(get (vis/contract #'fixture/reflect-value) \"parameters\") "
                             "(vis/doc 'fixture/reflect-value) (:name (first rows)) "
                             "(:vis/display (meta rows)) (:vis/display (meta (first rows)))])"))
          (let [frame (next-frame! host)
                facts (get-in frame [:payload :facts])
                row-text "tool fixture/reflect-value — Return the value."]
            (expect (= (service-call 1 3 "session.apropos" {:facts facts :pattern "reflect"}) frame))
            (expect (some #{"fixture/reflect-value"} (:names facts)))
            (expect (= "Return the value." (get-in facts [:docs :fixture/reflect-value])))
            (expect (not-any? #{"session/page"} (:names facts)))
            (host-reply! host {:id 1 :value {:value [{:kind "tool" :name "fixture/reflect-value" :body "Return the value."}]
                                             :row_displays [row-text] :__vis_display__ row-text}})
            (check-service! host 2 3 "session.doc" {:facts facts :target "fixture/reflect-value"} "Tool help.")
            (expect (= [true true (get-in echo-tool [:contract :parameters]) "Tool help." "fixture/reflect-value" row-text row-text]
                       (get-in (next-frame! host) [:value :value]))))
          (let [refreshed (assoc echo-tool :summary "Updated help.")]
            (bind-tools! host 4 [refreshed] [(:tool echo-tool)]))
          (eval! host 5 "(vis/doc \"fixture.reflect_value\")")
          (let [frame (next-frame! host)]
            (expect (= "fixture/reflect-value" (get-in frame [:payload :target])))
            (expect (= "Updated help." (get-in frame [:payload :facts :docs :fixture/reflect-value])))
            (host-reply! host {:id 3 :value "Updated help."}))
          (expect (= "Updated help." (get-in (next-frame! host) [:value :value])))
          (bind-tools! host 6 [] [(:tool echo-tool) "session.doc"])
          (eval! host 7 "[(some #{'fixture/reflect-value} (vis/tools)) (vis/contract 'fixture/reflect-value) (ns-resolve 'vis 'doc) (vis/apropos)]")
          (let [frame (next-frame! host)]
            (expect (= "" (get-in frame [:payload :pattern])))
            (expect (not-any? #{"fixture/reflect-value" "vis/doc"} (get-in frame [:payload :facts :names])))
            (host-reply! host {:id 4 :value {:value [] :row_displays [] :__vis_display__ "apropos: no matches"}}))
          (expect (= [nil nil nil []] (get-in (next-frame! host) [:value :value])))
          (eval! host 8 "(saved-doc)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (stop! host 9))))

  (it "keeps the legacy public names in this group"
      (let [bound '[ls grep show edit doc apropos contract tools]
            local '[session roots next-page pages all]
            waiting-for-host []
            all-names (into bound local)
            probe (str "(mapv str (filter (ns-publics 'vis) '" all-names "))")
            legacy (with-peer :legacy
                     (fn [host]
                       (legacy-hello! host)
                       (legacy-request! host 3 "bind_tools"
                                        {:tools (mapv #(hash-map :name (str "vis/" %) :id (str %)) bound) :remove []})
                       (get (legacy-request! host 4 "run_block" (str "(prn " probe ")")) :stdout)))
            current (with-worker
                      (fn [host]
                        (hello! host)
                        (bind-tools! host 2 file-tools [])
                        (let [found (guest-block! host 3 probe)]
                          (stop! host 4)
                          found)))]
        (expect (= (mapv str all-names) (edn/read-string legacy)))
        (expect (= (remove (set waiting-for-host) (edn/read-string legacy)) current)))))
