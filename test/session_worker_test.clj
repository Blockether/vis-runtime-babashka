(ns session-worker-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [legacy-blake2b :as blake2b]
            [session-transfer :as transfer])
  (:import [java.io BufferedReader ByteArrayInputStream ByteArrayOutputStream]
           [java.lang ProcessHandle]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util Arrays Base64]
           [java.util.zip ZipEntry ZipInputStream ZipOutputStream]))

(defn- awaited!
  [task]
  (try (let [result (deref task 6000 ::timeout)]
         (when (= ::timeout result) (throw (ex-info "The fixture timed out." {})))
         result)
       (finally (future-cancel task))))

(defn- with-peer
  [role test!]
  ;; A short directory keeps the Unix socket path inside its length limit on macOS.
  ;; Windows has no /tmp, and its temporary directory path is short enough.
  (let [dir (fs/create-temp-dir (cond-> {:prefix "vis-bb-"} (not (fs/windows?)) (assoc :dir "/tmp")))
        path (str (fs/path dir "s"))
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
        root (str (fs/absolutize "src"))
        package (str (fs/absolutize (or (System/getenv "VIS_BB_TEST_PACKAGE") "src")))
        argv (case role
               :extension [exe "--config" (str package "/bb.edn") "--classpath" package
                           (str package "/extension_worker.clj") path]
               :legacy [exe "--config" (str root "/bb.edn") "--classpath" root
                        (str (fs/absolutize "test/fixtures/legacy-worker/compiled_session_worker.clj.txt"))
                        path "fixture"]
               :session [exe "--config" (str root "/bb.edn") "--classpath" root
                         (str root "/session_worker.clj") path])]
    (try (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
           (.bind server (UnixDomainSocketAddress/of path))
           (let [worker (process/process argv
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
  (when (#{"hello" "eval" "stop" "cancel" "bind_tools" "bind_data" "capture" "restore" "park_eval" "resume_eval" "state_chunk" "capture_state" "restore_state" "migrate_state"} (:op frame))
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
   (expect (= {:id 1 :value {:protocol_version 1 :capabilities ["bind_tools" "bind_data" "host_call" "session_context" "session_services" "eval_park" "chunked_session" "migrate_state"]}} (next-frame! host)))))

(defn- eval!
  ([host id source] (eval! host id source {}))
  ([host id source limits]
   (request! host {:id id :op "eval" :block (str "block-" id) :source source :limits limits})))

(defn- eval-result!
  [host]
  (loop [events []]
    (let [frame (next-frame! host)]
      (if (:event frame) (recur (conj events frame)) [events frame]))))

(defn- guest-block! [host id source]
  (eval! host id source)
  (let [{:keys [error value settled]} (:value (second (eval-result! host)))]
    (expect (true? settled))
    (expect (nil? error))
    value))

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
          (eval! host 3 "[@(fixture/reflect-value 7 {:note \"yes\"}) (:doc (meta #'fixture/reflect-value)) (vis/gather (delay 42))]")
          (expect (= (host-call 1 3 {:value 7 :with_note "yes"}) (next-frame! host)))
          (host-reply! host {:id 1 :value {"ok" true}})
          (expect (= [{:ok true} "Return the value." [42]] (get-in (next-frame! host) [:value :value])))
          (eval! host 4 "@(fixture/reflect-value {:value 7 :with-note \"yes\"})")
          (expect (= (host-call 2 4 {:value 7 :with_note "yes"}) (next-frame! host)))
          (host-reply! host {:id 2 :value false})
          (expect (= false (get-in (next-frame! host) [:value :value])))
          (eval! host 5 "@(fixture/reflect-value 1 {:value 2})")
          (expect (= "invalid_arguments" (get-in (next-frame! host) [:value :error :code])))
          (stop! host 6))))

  (it "binds a var_keyword contract and sends its open names, as session.grep"
      (let [tool {:tool "fixture.search" :summary "Search."
                  :contract {:parameters [{:name "spec" :kind "var_keyword" :required false}]}}]
        (with-worker
          (fn [host]
            (hello! host)
            (bind-tools! host 2 [tool] [])
            (eval! host 3 "@(fixture/search {:query [\"x\"] :paths [\"src\"]})")
            (expect (= {:id 1 :op "host_call" :call "block-3" :service "fixture.search"
                        :payload {:query ["x"] :paths ["src"]}}
                       (next-frame! host)))
            (host-reply! host {:id 1 :value {"hits" 0}})
            (expect (= {:hits 0} (get-in (next-frame! host) [:value :value])))
            (eval! host 4 "@(fixture/search 1)")
            (expect (= "invalid_arguments" (get-in (next-frame! host) [:value :error :code])))
            (stop! host 5)))))

  (it "runs the parent history example from the child prompt"
      (let [guide (-> (slurp "test/fixtures/legacy-session-runtime.json") (json/parse-string true)
                      :session :presentation :guides :council_child)
            example (second (re-find #"For a missing fact, use `([^`]+)`" guide))
            tool {:tool "session.read_session" :summary "Read a saved session."
                  :contract {:parameters [{:name "session_id" :kind "keyword_only"}
                                          {:name "search" :kind "keyword_only"}]}}]
        (expect (string? example))
        (with-worker
          (fn [host]
            (hello! host)
            (bind-tools! host 2 [tool] [])
            (request! host {:id 3 :op "bind_data"
                            :slots {:session_context {:session {:agent {:parent_id "parent"}}}}})
            (expect (= {:id 3 :value nil} (next-frame! host)))
            (eval! host 4 example)
            (expect (= {:id 1 :op "host_call" :call "block-4" :service "session.read_session"
                        :payload {:session_id "parent" :search "words"}}
                       (next-frame! host)))
            (host-reply! host {:id 1 :value {"turns" [{"position" 2}]}})
            (expect (= {:turns [{:position 2}]} (get-in (next-frame! host) [:value :value])))
            (stop! host 5)))))

  (it "gives the guest a typed host fault, with its optional data"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (let [error {:code "tool_failed" :message "The fixture failed." :data {:reason "fixture"}}]
            (eval! host 3 (str "(try @(fixture/reflect-value 1) (catch clojure.lang.ExceptionInfo e "
                               "[(:code (ex-data e)) (ex-message e) (get (:data (ex-data e)) \"reason\")]))"))
            (expect (= (host-call 1 3 {:value 1}) (next-frame! host)))
            (host-reply! host {:id 1 :error error})
            (expect (= ["tool_failed" "The fixture failed." "fixture"] (get-in (next-frame! host) [:value :value])))
            (eval! host 4 "@(fixture/reflect-value 2)")
            (expect (= (host-call 2 4 {:value 2}) (next-frame! host)))
            (host-reply! host {:id 2 :error error})
            ;; The message names the line of the tool call that failed.
            (expect (= (assoc error :message (str "The fixture failed.\n\n"
                                                  "1: @(fixture/reflect-value 2)\n"
                                                  "   ^^^^^^^^^^^^^^^^^^^^^^^^^^"))
                       (get-in (next-frame! host) [:value :error]))))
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
          (eval! host 6 "@(saved 7)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (bind-tools! host 7 [echo-tool] [])
          (eval! host 8 "@(saved 7)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (eval! host 9 "@(fixture/reflect-value 7)")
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
          (eval! host 4 "@(fixture/reflect-value 7)")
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
  (it "routes concurrent extension service replies by ID"
      (with-peer :extension
        (fn [{:keys [dir] :as host}]
          (spit (fs/file dir "fixture.clj")
                "(ns fixture (:require [vis :as vis])) (vis/defasync probe [] (vis/state-dir))")
          (request! host {:id 1 :op "hello" :role "extension" :protocol_version 1 :limits {}})
          (expect (= 1 (:id (next-frame! host))))
          (request! host {:id 2 :op "bind" :package_dir (str dir) :implementation "fixture.clj#fixture"
                          :declaration {:tools [{:id "probe" :parameters []}]}})
          (expect (= {:id 2 :value {:bound ["probe"]}} (next-frame! host)))
          (doseq [[id call] [[3 "first"] [4 "second"]]]
            (request! host {:id id :op "call" :call call :target "probe" :kind "tool" :arguments {}}))
          (let [a (next-frame! host) b (next-frame! host)]
            (expect (= #{"first" "second"} (set (map :call [a b]))))
            (doseq [{:keys [id call]} [b a]] (host-reply! host {:id id :value call})))
          (expect (= #{{:id 3 :value "first"} {:id 4 :value "second"}}
                     (set [(next-frame! host) (next-frame! host)])))
          (stop! host 5))))

  (it "distinguishes a null service value from a missing reply field"
      (with-peer :extension
        (fn [{:keys [dir] :as host}]
          (spit (fs/file dir "fixture.clj")
                "(ns fixture (:require [vis :as vis])) (vis/defasync probe [] (vis/state-dir))")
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

(defdescribe async-tool-calls
  (it "starts calls before deref and returns results in argument order"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(let [a (fixture/reflect-value 7) b (fixture/reflect-value 8)] (vis/gather a b))")
          (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
          (expect (= (host-call 2 3 {:value 8}) (next-frame! host)))
          (host-reply! host {:id 2 :value false})
          (host-reply! host {:id 1 :value nil})
          (expect (= [nil false] (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "names the unawaited tool and its line, then ignores its late reply"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "nil\n(fixture/reflect-value 7)\n:done")
          (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
          (let [error (get-in (next-frame! host) [:value :error])]
            (expect (= "unawaited_call" (:code error)))
            (expect (str/includes? (:message error) "2: (fixture/reflect-value 7)")))
          (host-reply! host {:id 1 :value 70})
          (eval! host 4 "@(fixture/reflect-value 8)")
          (expect (= (host-call 2 4 {:value 8}) (next-frame! host)))
          (host-reply! host {:id 2 :value 80})
          (expect (= 80 (get-in (next-frame! host) [:value :value])))
          (stop! host 5)))))

(defdescribe session-host-calls
  (it "accepts a null host value and closes on an ID-only host reply"
      (with-worker
        (fn [{:keys [worker] :as host}]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 "(nil? @(fixture/reflect-value 7))")
          (expect (= (host-call 1 3 {:value 7}) (next-frame! host)))
          (host-reply! host {:id 1 :value nil})
          (expect (= {:id 3 :value {:stdout "" :settled true :value true}} (next-frame! host)))
          (eval! host 4 "@(fixture/reflect-value 7)")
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
          (eval! host 3 "(vis/gather (fixture/reflect-value 7) (fixture/reflect-value 8))")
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
          (eval! host 3 (str "(let [calls (mapv fixture/reflect-value (range 17))] "
                             "(try @(peek calls) (catch clojure.lang.ExceptionInfo e "
                             "(println (:code (ex-data e))))) "
                             "(apply vis/gather (pop calls)) @(fixture/reflect-value 42))"))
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
          (eval! host 3 "@(fixture/reflect-value (apply str (repeat 4096 \"a\")))")
          (expect (= "frame_limit" (get-in (next-frame! host) [:value :error :code])))
          (eval! host 4 "@(fixture/reflect-value 7)")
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
                             "(try @(fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
                             "(:code (ex-data e)))))) nil"))
          (expect (true? (get-in (next-frame! host) [:value :settled])))
          (eval! host 4 "(deliver gate true) @delayed")
          (expect (= "no_active_block" (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "drops a cancelled reply without cancelling another tool call"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [echo-tool] [])
          (eval! host 3 (str "(let [drop (fixture/reflect-value 1) keep (fixture/reflect-value 2)] "
                             "(vis/cancel drop) "
                             "[(try @drop (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))) @keep])"))
          (expect (= (host-call 1 3 {:value 1}) (next-frame! host)))
          (expect (= (host-call 2 3 {:value 2}) (next-frame! host)))
          (host-reply! host {:id 1 :value "late"})
          (host-reply! host {:id 2 :value "done"})
          (expect (= ["cancelled" "done"] (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "drains typed faults when the host cancels or stops with a call pending"
      (doseq [[op code] [["cancel" "cancelled"] ["stop" "stopped"]]]
        (with-worker
          (fn [host]
            (hello! host)
            (bind-tools! host 2 [echo-tool] [])
            (eval! host 3 (str "(try @(fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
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
          (eval! host 3 (str "(try @(fixture/reflect-value 7) (catch clojure.lang.ExceptionInfo e "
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
                                      :error {:code "eval_error"
                                              :message (str "Exception: failure\n\n"
                                                            "1: …before\") (binding [*out* *err*] (print \" error\")) (throw (Exception. \"failure\"))\n"
                                                            "                                                      ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^")}}}
                       reply)))
          (eval! host 3 "#=(+ 1 2)")
          (let [{:keys [error settled]} (:value (next-frame! host))]
            (expect (= "eval_error" (:code error)))
            (expect (false? settled)))
          (eval! host 4 "(+ 20 22)")
          (expect (= {:id 4 :value {:stdout "" :settled true :value 42}} (next-frame! host)))
          (stop! host 5))))

  (it "names the line where a block failed, so the model can tell which call failed"
      (with-worker
        (fn [host]
          (hello! host)
          (let [message (fn [id source]
                          (eval! host id source)
                          (get-in (second (eval-result! host)) [:value :error :message]))]
            (expect (= (str "StringIndexOutOfBoundsException: Range [10, 3) out of bounds for length 3\n\n"
                            "3: (subs s 10)\n   ^^^^^^^^^^^")
                       (message 2 "(def s \"abc\")\n(clojure.string/index-of s \"a\")\n(subs s 10)")))
            (expect (= "Unable to resolve symbol: foo\n\n2: (foo 2)\n   ^^^^^^^"
                       (message 3 "(println 1)\n(foo 2)")))
            (expect (= "EOF while reading, expected ] to match [ at [1,8]\n\n1: (def x [1 2\n          ^^^^"
                       (message 4 "(def x [1 2\n(def y 3)")))
            (expect (= "Unmatched delimiter: )\n\n1: (def x 1))\n            ^"
                       (message 5 "(def x 1))")))
            (expect (= "IndexOutOfBoundsException\n\n2:   (nth [1 2] 5))\n     ^^^^^^^^^^^^^"
                       (message 6 "(do (println 1)\n  (nth [1 2] 5))")))
            (expect (= "boom {:k 1}\n\n1: (throw (ex-info \"boom\" {:k 1}))\n   ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^"
                       (message 7 "(throw (ex-info \"boom\" {:k 1}))")))
            (expect (= (str "StringIndexOutOfBoundsException: Range [10, 4) out of bounds for length 4\n\n"
                            "1: (def t \"żółw\") (subs t 10)\n                  ^^^^^^^^^^^")
                       (message 8 "(def t \"żółw\") (subs t 10)")))
            (expect (= "ArithmeticException: Divide by zero\n\n2: (let [x 2]\n   ^^^^^^^^^^"
                       (message 9 "(def a 1)\n(let [x 2]\n  (/ x 0))")))
            (expect (= "NullPointerException\n\n2:   (inc nil)\n     ^^^^^^^^^"
                       (message 10 "(def b 2)\n  (inc nil)")))
            (expect (= "ArithmeticException: Divide by zero\n\n1: (defn f [] (/ 1 0)) (f)\n                       ^^^"
                       (message 11 "(defn f [] (/ 1 0)) (f)"))))
          (eval! host 12 "(+ 20 22)")
          (expect (= {:id 12 :value {:stdout "" :settled true :value 42}} (next-frame! host)))
          (stop! host 13))))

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

  (it "refuses unnegotiated operations without closing the connection"
      (with-worker
        (fn [host]
          (hello! host)
          (let [seal {:size 1 :digest (apply str (repeat 64 "a"))}
                frame {:id 2 :op "check_source" :source_ref seal}]
            (record! "check_source_request" frame)
            (request! host frame)
            (expect (= "unsupported" (get-in (next-frame! host) [:error :code]))))
          (stop! host 3))))

  (it "consumes a refused sealed source and accepts a fresh upload"
      (with-worker
        (fn [host]
          (hello! host)
          (let [frame {:op "state_chunk" :action "write" :offset 0 :data "NDI="}
                send! (fn [id op] (request! host (assoc op :id id)) (next-frame! host))
                sealed (fn [digest] {:op "eval" :block "sealed" :limits {} :source_ref {:size 2 :digest digest}})]
            (expect (= {:id 2 :value nil} (send! 2 frame)))
            (expect (= "invalid_source" (get-in (send! 3 (sealed (apply str (repeat 64 "a")))) [:error :code])))
            (expect (= {:id 4 :value nil} (send! 4 frame)))
            (expect (= 42 (get-in (send! 5 (sealed "73475cb40a568e8da8a045ced110137e159f890ac4da883b6b17dc651b3a8049")) [:value :value]))))
          (stop! host 6))))

  (it "verifies checkpoint seals and preserves state on a refused restore"
      (with-worker
        (fn [host]
          (hello! host)
          (let [send! (fn [id op] (request! host (assoc op :id id)) (next-frame! host))]
            (expect (= 42 (guest-block! host 2 "(def saved 42) saved")))
            (let [seal (:value (send! 3 {:op "capture_state"}))
                  chunk (:value (send! 4 {:op "state_chunk" :action "read" :offset 0 :size (:size seal)}))
                  upload {:op "state_chunk" :action "write" :offset 0 :data (:data chunk)}
                  restore {:op "restore_state" :seal seal}]
              (record! "state_seal" seal)
              (record! "state_chunk_result" chunk)
              (expect (= {:id 5 :value nil} (send! 5 upload)))
              (expect (= "invalid_state"
                         (get-in (send! 6 (assoc-in restore [:seal :digest] (apply str (repeat 64 "a")))) [:error :code])))
              (expect (= 42 (guest-block! host 7 "saved")))
              (expect (= {:id 8 :value nil} (send! 8 upload)))
              (expect (= {:id 9 :value nil} (send! 9 restore)))
              (expect (= 42 (guest-block! host 10 "saved")))))
          (stop! host 11))))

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
  ;; The legacy fixture loads its own SDK. This request only checks the acknowledgement.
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
              ;; The frozen protocol 3 worker ends a line with the platform line separator.
              (expect (= {:stdout (str (pr-str expected) (if (fs/windows?) "\r\n" "\n"))}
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

(defn- service-rows [rows]
  (mapv (fn [[id required optional summary]]
          {:tool (str "session." id)
           :summary summary
           :contract {:parameters (into (mapv #(hash-map :name % :required true) required)
                                        (map #(hash-map :name % :required false)) optional)}})
        rows))

(def ^:private file-tools
  (service-rows
   [["ls" [] ["paths" "options"] "List paths."]
    ["grep" [] ["query" "paths" "include" "exclude" "is_literal" "context" "limit" "offset"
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
          (eval! host 3 (str "(let [listing @(vis/ls [\"src\" {:path \"docs\" :depth 2}] {:limit 1}) "
                             "hits @(vis/grep {:query \"two\" :path [\"src\"] :context-lines 0 :limit 1}) "
                             "lines @(vis/show \"src/rows.txt\" {:start 2 :limit 1}) "
                             "preview @(vis/edit \"src/rows.txt\" [[\"two\" \"changed\"]])] "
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
          (eval! host 4 "@(vis/ls \"src\" {:as-paths true})")
          (check-service! host 5 4 "session.ls" {:paths "src" :options {:as_paths true}} ["src/rows.txt"])
          (expect (= ["src/rows.txt"] (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "bounds large show ranges before the host call"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (eval! host 3 (str "@(vis/show \"rows.txt\" 1208925819614629174706176N "
                             "1208925819614629174706176N {:limit 1208925819614629174706176N})"))
          (check-service! host 1 3 "session.show"
                          {:path "rows.txt" :start 9007199254740991 :end 9007199254740991 :limit 9007199254740991}
                          (page-reply "rows.txt  0 lines of 1" nil nil {}))
          (expect (true? (get-in (next-frame! host) [:value :settled])))
          (stop! host 4))))

  (it "passes only sealed requests for next, pages, and all, and preserves their results"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (eval! host 3 "(def first-page @(vis/show \"rows.txt\" 1 nil {:limit 1})) nil")
          (check-service! host 1 3 "session.show" {:path "rows.txt" :start 1 :end nil :limit 1}
                          (page-reply "1│ one" 2 "first-token" {}))
          (expect (= {:id 3 :value {:stdout "" :settled true :value nil}} (next-frame! host)))
          (eval! host 4 (str "(let [tail @(vis/next-page first-page)] "
                             "[(str tail) @(vis/next-page tail) (:is-capped tail) "
                             "(mapv str @(vis/pages first-page)) (mapv str @(vis/pages first-page 2)) "
                             "@(vis/pages first-page 0) @(vis/all first-page) @(vis/all first-page nil)])"))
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
          (eval! host 6 "@(vis/next-page first-page)")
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
          (eval! host 4 (str "(try @(vis/edit (str (:refs vis/roots) \"/closed.txt\") \"old\" \"new\") "
                             "(catch clojure.lang.ExceptionInfo e [(get vis/session \"id\") (:code (ex-data e)) "
                             "(:file/error-type (ex-data e)) (ex-message e)]))"))
          (check-service! host 1 4 "session.edit" {:path "/refs/closed.txt" :old "old" :new "new"}
                          {:__vis_file_error__ {:kind "PermissionError" :message "The path is not open for writes."}})
          (expect (= ["fixture" "PermissionError" "PermissionError" "The path is not open for writes."]
                     (get-in (next-frame! host) [:value :value])))
          (eval! host 5 "@(vis/show \"missing.txt\")")
          (check-service! host 2 5 "session.show" {:path "missing.txt"}
                          {:__vis_file_error__ {:kind "FileNotFoundError" :message "The file is missing."}})
          (expect (= {:code "FileNotFoundError"
                      :message "The file is missing.\n\n1: @(vis/show \"missing.txt\")\n   ^^^^^^^^^^^^^^^^^^^^^^^^^"}
                     (get-in (next-frame! host) [:value :error])))
          (eval! host 6 "(try @(vis/show \"missing.txt\") (catch Exception e (:file/error-type (ex-data e))))")
          (expect (= "session.show" (:service (next-frame! host))))
          (host-reply! host {:id 3 :error {:code "FileNotFoundError" :message "The file is missing."}})
          (expect (= "FileNotFoundError" (get-in (next-frame! host) [:value :value])))
          (stop! host 7)))))

(defdescribe session-catalog
  (it "sends the installed view builders and their help to discovery"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 file-tools [])
          (eval! host 3 "@(vis/apropos \"^vis.ui.board/issue$\")")
          (let [frame (next-frame! host)
                facts (get-in frame [:payload :facts])]
            (expect (some #{"vis.ui.board/issue"} (:names facts)))
            (expect (seq (get-in facts [:docs :vis.ui.board/issue])))
            (expect (not-any? #{"vis.ui/build-fields"} (:names facts)))
            (host-reply! host {:id 1 :value {:value [] :row_displays []}}))
          (expect (= [] (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "uses current bindings for contracts and help, and keeps discovery display data"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (conj file-tools echo-tool) [])
          (eval! host 3 (str "(def saved-doc vis/doc) "
                             "(let [rows @(vis/apropos #\"reflect\")] "
                             "[(boolean (some #{'fixture/reflect-value} (vis/tools))) "
                             "(symbol? (first (vis/tools))) "
                             "(get (vis/contract #'fixture/reflect-value) \"parameters\") "
                             "@(vis/doc 'fixture/reflect-value) (:name (first rows)) "
                             "(:vis/display (meta rows)) (:vis/display (meta (first rows)))])"))
          (let [frame (next-frame! host)
                facts (get-in frame [:payload :facts])
                row-text "tool fixture/reflect-value — Return the value."]
            (expect (= (service-call 1 3 "session.apropos" {:facts facts :pattern "reflect"}) frame))
            (expect (= {:session.apropos "vis/apropos" :session.doc "vis/doc" :session.show "vis/show"}
                       (select-keys (:service_names facts) [:session.apropos :session.doc :session.show])))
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
          (eval! host 5 "@(vis/doc \"fixture.reflect_value\")")
          (let [frame (next-frame! host)]
            (expect (= "fixture/reflect-value" (get-in frame [:payload :target])))
            (expect (= "Updated help." (get-in frame [:payload :facts :docs :fixture/reflect-value])))
            (host-reply! host {:id 3 :value "Updated help."}))
          (expect (= "Updated help." (get-in (next-frame! host) [:value :value])))
          (bind-tools! host 6 [] [(:tool echo-tool) "session.doc"])
          (eval! host 7 "[(some #{'fixture/reflect-value} (vis/tools)) (vis/contract 'fixture/reflect-value) (ns-resolve 'vis 'doc) @(vis/apropos)]")
          (let [frame (next-frame! host)]
            (expect (= "" (get-in frame [:payload :pattern])))
            (expect (not-any? #{"fixture/reflect-value" "vis/doc"} (get-in frame [:payload :facts :names])))
            (host-reply! host {:id 4 :value {:value [] :row_displays [] :__vis_display__ "apropos: no matches"}}))
          (expect (= [nil nil nil []] (get-in (next-frame! host) [:value :value])))
          (eval! host 8 "@(saved-doc)")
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

(def ^:private artifact-tools
  (service-rows
   [["attach" ["source"] ["options"] "Attach a file or open an app."]
    ["list_attachments" [] ["filename"] "List attachments."]
    ["get_attachment" ["target"] ["version"] "Get an attachment."]
    ["read_attachment" ["target"] ["version"] "Read attachment bytes."]
    ["show_attachment" ["target"] ["version"] "Show an attachment."]]))

(def ^:private shell-tools
  (service-rows
   [["shell" ["options"] [] "Start a shell."]
    ["shell_operation" ["handle" "operation" "options"] [] "Operate on a shell."]
    ["shell_wait" ["handles" "timeout"] [] "Wait for the first shell."]]))

(defn- shell-ref [name] {:id (str "task-" name) :token (str "generation-" name)})

(defn- shell-start! [host id block name options & [snapshot]]
  (check-service! host id block "session.shell" {:options options}
                  (assoc (shell-ref name) :name name
                         :snapshot (merge {:status "running" :out ""} snapshot) :display "shell: running")))

(defn- shell-operation! [host id block name operation options reply]
  (check-service! host id block "session.shell_operation"
                  {:handle (shell-ref name) :operation operation :options options} reply))

(defn- shell-wait! [host id block names seconds reply]
  (check-service! host id block "session.shell_wait"
                  {:handles (mapv shell-ref names) :timeout seconds} reply))

(defn- shell-outcome [snapshot]
  {:done [0] :pending [] :finished [{:snapshot snapshot :display (str "shell: " (:status snapshot))}]})

(defdescribe session-tasks
  (it "runs both stages of gathered foreground shells concurrently"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "(vis/gather (vis/bash \"first\") (vis/bash \"second\"))")
          (let [a (next-frame! host) b (next-frame! host)]
            (expect (= ["first" "second"] (mapv #(get-in % [:payload :options :command]) [a b])))
            (doseq [{:keys [id payload]} [a b]]
              (host-reply! host {:id id :value (shell-ref (get-in payload [:options :command]))})))
          (let [a (next-frame! host) b (next-frame! host)]
            (expect (= ["session.shell_wait" "session.shell_wait"] (mapv :service [a b])))
            (expect (= #{[(shell-ref "first")] [(shell-ref "second")]}
                       (set (map #(get-in % [:payload :handles]) [a b]))))
            (doseq [{:keys [id payload]} [b a]]
              (host-reply! host {:id id :value (shell-outcome {:status "exited" :out (subs (get-in payload [:handles 0 :id]) 5)})})))
          (expect (= ["first" "second"] (mapv :out (get-in (next-frame! host) [:value :value]))))
          (stop! host 4))))

  (it "returns the finished result from a foreground shell"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "@(vis/bash \"printf hello\")")
          (shell-start! host 1 3 "sh" {:command "printf hello"})
          (let [final {:id "sh" :status "exited" :exit 0 :out "hello"}]
            (shell-wait! host 2 3 ["sh"] 30.0 (shell-outcome final))
            (expect (= final (get-in (next-frame! host) [:value :value]))))
          (stop! host 4))))

  (it "returns a live shell and log cursor after the foreground wait expires"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "(def sh @(vis/bash \"sleep 60\" {:wait 0.001})) sh")
          (shell-start! host 1 3 "sh" {:command "sleep 60"}
                        {:id "sh" :log_path "/tmp/shell.log" :next_offset 12 :note "Host note."})
          (shell-wait! host 2 3 ["sh"] 0.001 {:done [] :pending [0] :finished []})
          (let [handle (get-in (next-frame! host) [:value :value :__vis_shell_task__])]
            (expect (= "task-sh" (:id handle)))
            (expect (= ["sh" "running" "/tmp/shell.log" 12 "Host note. Moved to the background. See session[\"shells\"]."]
                       ((juxt :id :status :log_path :next_offset :note) (:snapshot handle)))))
          (eval! host 4 "@(vis/result sh 5)")
          (let [final {:id "sh" :status "exited" :exit 0}]
            (shell-wait! host 3 4 ["sh"] 0.005 (shell-outcome final))
            (expect (= final (get-in (next-frame! host) [:value :value]))))
          (stop! host 5))))

  (it "adapts shell lifecycle, results and partial log pages"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (into shell-tools (filter #(= "session.page" (:tool %)) file-tools)) [])
          (eval! host 3 (str "(def a @(vis/bash \"printf hello\" {:background true :id \"alpha\" :is-tty true :stdin (.getBytes \"hi\")})) "
                             "(def b @(vis/bash {:op \"attach\" :id \"beta\"})) "
                             "(let [s @(vis/snapshot a) send @(vis/send a {:text \"yes\" :is-enter true}) "
                             "page @(vis/logs a {:offset 0 :lines 1}) tail @(vis/next-page page) "
                             "win @(vis/logs a {:max-pages 2}) "
                             "first @(vis/wait-first [a b] 250) waited @(vis/wait a 0) value @(vis/result a) "
                             "cancel @(vis/cancel b) status @(vis/wait b 10)] "
                             "[(:vis/task (meta a)) (get-in a [\"__vis_shell_task__\" \"kind\"]) (get-in a [\"__vis_shell_task__\" \"name\"]) "
                             "(get s \"status\") (:vis/display (meta s)) send (str page) (:next-offset page) "
                             "(get page \"out\") (str tail) win (= [a] (:done first)) (= [b] (:pending first)) "
                             "(get waited \"state\") (get value \"exit\") cancel (get status \"state\")])"))
          (shell-start! host 1 3 "alpha" {:command "printf hello" :id "alpha" :is_tty true :stdin {:base64 "aGk="}})
          (shell-start! host 2 3 "beta" {:op "attach" :id "beta"})
          (shell-operation! host 3 3 "alpha" "snapshot" {} {:snapshot {:status "running"} :display "still running"})
          (shell-operation! host 4 3 "alpha" "send" {:text "yes" :is_enter true} nil)
          (shell-operation! host 5 3 "alpha" "logs" {:offset 0 :lines 1}
                            (page-reply "hello\n" 6 "log-cursor" {:out "hello\n"}))
          (check-service! host 6 3 "session.page" {:request {:door "page_next" :token "log-cursor"}}
                          (page-reply "world\n" nil "log-end" {:out "world\n"}))
          (shell-operation! host 7 3 "alpha" "logs" {:max_pages 2} "hello\nworld\n")
          (let [final {:status "exited" :exit 7 :out "hello"}]
            (shell-wait! host 8 3 ["alpha" "beta"] 0.25 (assoc (shell-outcome final) :pending [1]))
            (shell-wait! host 9 3 ["alpha"] 0.0 (shell-outcome final))
            (shell-wait! host 10 3 ["alpha"] 1.0 (shell-outcome final)))
          (shell-operation! host 11 3 "beta" "cancel" {} true)
          (shell-wait! host 12 3 ["beta"] 0.01 (shell-outcome {:status "stopped" :exit 143}))
          (expect (= [true "shell" "alpha" "running" "still running" nil "hello\n" 6 "hello\n" "world\n"
                      "hello\nworld\n" true true "done" 7 true "cancelled"]
                     (get-in (next-frame! host) [:value :value])))
          (let [state (capture! host 4)]
            (expect (= {"a" "not_serializable", "b" "not_serializable"} (update-keys (:omissions state) name))))
          (stop! host 5))))

  (it "keeps failures and pending results distinct and rejects replaced bindings"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "(def sh @(vis/bash \"sleep 1\" {:background true})) nil")
          (shell-start! host 1 3 "sh" {:command "sleep 1"})
          (expect (true? (get-in (next-frame! host) [:value :settled])))
          (eval! host 4 "@(vis/wait sh 0)")
          (shell-wait! host 2 4 ["sh"] 0.0 {:done [] :pending [0] :finished []})
          (expect (= {:state "running"} (get-in (next-frame! host) [:value :value])))
          (eval! host 5 "@(vis/result sh 5)")
          (shell-wait! host 3 5 ["sh"] 0.005 (shell-outcome {:status "failed" :note "The log file failed."}))
          (expect (= {:code "task_failed" :message "The log file failed.\n\n1: @(vis/result sh 5)\n   ^^^^^^^^^^^^^^^^^^"}
                     (get-in (next-frame! host) [:value :error])))
          (bind-tools! host 6 shell-tools (mapv :tool shell-tools))
          (eval! host 7 "@(vis/snapshot sh)")
          (expect (= "stale_binding" (get-in (next-frame! host) [:value :error :code])))
          (stop! host 8))))

  (it "drains an outstanding shell wait on cancellation"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "@(vis/bash \"sleep 1\" {:wait 1})")
          (shell-start! host 1 3 "sh" {:command "sleep 1"})
          (expect (= (service-call 2 3 "session.shell_wait" {:handles [(shell-ref "sh")] :timeout 1.0})
                     (next-frame! host)))
          (request! host {:id 4 :op "cancel" :call "block-3"})
          (expect (= {:id 4 :value nil} (next-frame! host)))
          (let [reply (next-frame! host)]
            (expect (= [3 false "cancelled"] [(:id reply) (get-in reply [:value :settled])
                                              (get-in reply [:value :error :code])])))
          (expect (nil? (next-frame! host)))
          (exit! host))))

  (it "keeps a general Task result alive after the eval deadline when the host parks it"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (service-rows [["app_operation" ["view_id" "operation"] ["options"] "Use a live app."]
                                             ["task_wait" ["handles" "mode"] ["timeout_ms"] "Wait for a Task."]]) [])
          (eval! host 3 "@(vis/result @(vis.ui/changed \"app\"))" {:timeout_ms 500})
          (check-service! host 1 3 "session.app_operation"
                          {:view_id "app" :operation "watch" :options {:after 0 :after_seq 0}} {:id "task" :token "token"})
          (expect (= "session.task_wait" (:service (next-frame! host))))
          (request! host {:id 4 :op "park_eval" :block "block-3" :budget_ms 2500})
          (expect (= {:id 4 :value {:park 4}} (next-frame! host)))
          (Thread/sleep 600)
          (request! host {:id 5 :op "resume_eval" :block "block-3" :park 4})
          (expect (= {:id 5 :value {:park 4}} (next-frame! host)))
          (host-reply! host {:id 2 :value {:done [0] :pending [] :outcomes [{:state "done" :value 42}]}})
          (expect (= 42 (get-in (next-frame! host) [:value :value])))
          (stop! host 6))))

  (it "keeps the eval deadline while the host has not finished a shell wait"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 shell-tools [])
          (eval! host 3 "@(vis/bash \"sleep 1\" {:wait 60})" {:timeout_ms 350})
          (shell-start! host 1 3 "sh" {:command "sleep 1"})
          (expect (= (service-call 2 3 "session.shell_wait" {:handles [(shell-ref "sh")] :timeout 30.0})
                     (next-frame! host)))
          (let [reply (next-frame! host)]
            (expect (= [3 false "timeout"] [(:id reply) (get-in reply [:value :settled])
                                            (get-in reply [:value :error :code])])))
          (expect (nil? (next-frame! host)))
          (exit! host)))))

(defdescribe session-artifacts
  (it "normalizes the attachment fields from both host wire shapes"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 artifact-tools [])
          (eval! host 3 (str "(mapv (fn [id] (let [row @(vis/attachment id)] "
                             "[(get row \"media_type\") (get row \"is_pending\")])) [\"a\" \"b\"])"))
          (check-service! host 1 3 "session.get_attachment" {:target "a"}
                          {:media-type "image/png" :is-pending false})
          (check-service! host 2 3 "session.get_attachment" {:target "b"}
                          {:media_type "image/png" :is_pending true})
          (expect (= [["image/png" false] ["image/png" true]] (get-in (next-frame! host) [:value :value])))
          (stop! host 4))))

  (it "does not emit the preview for a model-only attachment"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 artifact-tools [])
          (eval! host 3 "(get @(vis/attach \"rows.csv\" {:audience \" Model \"}) \"id\")")
          (check-service! host 1 3 "session.attach" {:source "rows.csv" :options {:audience " Model "}}
                          {:__vis_print__ "Hidden table" :value {:id "a1" :audience "user"}})
          (let [[events result] (eval-result! host)]
            (expect (empty? events))
            (expect (= "a1" (get-in result [:value :value]))))
          (stop! host 4))))

  (it "uses the attachment services and keeps bytes, rows, and typed errors"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 artifact-tools [])
          (let [row {:id "a1" :filename "sample.png" :media_type "image/png" :size 3 :version 1}]
            (eval! host 3 (str "(let [a @(vis/attach (byte-array [1 2 3]) {:filename \"sample.png\" :media-type \"image/png\"}) "
                               "listed @(vis/attachments \"sample.png\") known @(vis/attachment a {:version 1}) "
                               "data @(vis/read-attachment \"a1\" 1) shown @(vis/show-attachment a)] "
                               "[(get a \"id\") (= [a] listed) (= a known) (vec data) (get shown \"size\")])"))
            (check-service! host 1 3 "session.attach" {:source {:base64 "AQID"} :options {:filename "sample.png" :media_type "image/png"}}
                            {:__vis_print__ nil :value row})
            (check-service! host 2 3 "session.list_attachments" {:filename "sample.png"} [row])
            (check-service! host 3 3 "session.get_attachment" {:target {:id "a1" :filename "sample.png"} :version 1} row)
            (check-service! host 4 3 "session.read_attachment" {:target "a1" :version 1} "AQID")
            (check-service! host 5 3 "session.show_attachment" {:target {:id "a1" :filename "sample.png"}}
                            ["a1" "sample.png" "image/png" 3])
            (expect (= ["a1" true true [1 2 3] 3] (get-in (next-frame! host) [:value :value])))
            (eval! host 4 "(try @(vis/read-attachment \"a1\" \"bad\") (catch clojure.lang.ExceptionInfo e (:file/error-type (ex-data e))))")
            (check-service! host 6 4 "session.read_attachment" {:target "a1" :version "bad"}
                            {:__vis_file_error__ {:kind "ValueError" :message "The version must be an integer."}})
            (expect (= "ValueError" (get-in (next-frame! host) [:value :value]))))
          (stop! host 5))))

  (it "builds and attaches an app, reopens state and refuses unbound media"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 artifact-tools [])
          (let [node {:id "p" :type "paragraph" :text "Text"}
                view {:title "Fixture" :placement "attachment" :nodes [node]}
                row {:view_id "app1" :view {:seq 0}}]
            (eval! host 3 (str "(let [p (vis.ui/paragraph \"p\" \"Text\") app @(vis/attach (vis.ui/app \"Fixture\" p)) "
                               "state @(vis.ui/state app) same @(vis/attach app) "
                               "media (try @(vis.ui.picture/type [1 2]) (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))] "
                               "[p (= app state same) media])"))
            (check-service! host 1 3 "session.attach" {:source {:app {:op "open" :view view}}} {:__vis_print__ nil :value row})
            (doseq [id [2 3]]
              (check-service! host id 3 "session.attach" {:source {:app {:op "state" :view_id "app1"}}}
                              {:__vis_print__ nil :value row}))
            (let [result (get-in (next-frame! host) [:value :value])]
              (expect (= [node true "unavailable"] result))
              (record! "view/component" (first result))))
          (stop! host 4))))

  (it "refuses each media operation and does not send an unbound host call"
      (with-worker
        (fn [host]
          (hello! host)
          (let [waiting-for-media '[@(vis.ui/picture "https://example.org/a.png")
                                    @(vis.ui/image "img" "/a.png" "Picture")
                                    @(vis.ui/media "clip" "/a.mp3" "Sound")
                                    @(vis.ui.canvas/picture "/a.png" "Picture")
                                    @(vis.ui.picture/type [1 2])]
                script (str "[" (str/join " " (map (fn [call]
                                                     (str "(try " (pr-str call) " (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))"))
                                                   waiting-for-media)) "]")]
            (expect (= (vec (repeat (count waiting-for-media) "unavailable")) (guest-block! host 2 script))))
          (stop! host 3))))

  (it "keeps the legacy public names, including operations that report unavailable"
      (let [all-names '[vis/bash vis/snapshot vis/send vis/logs vis/cancel vis/wait vis/wait-first vis/result
                        vis/attach vis/attachments vis/attachment vis/read-attachment vis/show-attachment
                        vis.ui/state vis.ui/events vis.ui/changed vis.ui/patch vis.ui/close]
            probe (str "(into [] (comp (filter #(ns-resolve (symbol (namespace %)) (symbol (name %)))) (map str)) '" all-names ")")
            legacy (with-peer :legacy
                     (fn [host]
                       (legacy-hello! host)
                       (legacy-request! host 3 "bind_tools"
                                        {:tools (mapv #(hash-map :name (str %) :id (str %)) all-names) :remove []})
                       (edn/read-string (get (legacy-request! host 4 "run_block" (str "(prn " probe ")")) :stdout))))
            current (with-worker
                      (fn [host]
                        (hello! host)
                        (bind-tools! host 2 (into shell-tools artifact-tools) [])
                        (let [found (guest-block! host 3 probe)]
                          (stop! host 4)
                          found)))]
        (expect (= (mapv str all-names) legacy))
        (expect (= legacy current)))))

(def ^:private coordination-calls
  [["read-session" [] ["target" "view" "search"] '@(vis/read_session "parent" {:view "blocks" :search "one fact"})
    {:target "parent" :view "blocks" :search "one fact"} {:view "blocks" :matches []}]
   ["get-session" [] ["target"] '@(vis/get_session) {} nil]
   ["list-sessions" [] ["search" "cursor" "limit"] '@(vis/list_sessions "open" {:cursor "last" :limit 2})
    {:search "open" :cursor "last" :limit 2} [{:id "next"}]]
   ["main-agent-instructions" [] [] '@(vis/main_agent_instructions) {} {:is_found false}]
   ["update_goal" ["status"] [] '@(vis/update_goal :paused) {:status "paused"} {:goal_status "paused"}]
   ["session.fold_session" ["key"] ["gist"] '@(vis/fold_session ["t1" "t2/i3"] "Keep this.")
    {:key ["t1" "t2/i3"] :gist "Keep this."} "Folded."]
   ["council.members" [] ["group_id"] '@(council/members) {} [{:session_id "child"}]]
   ["council.threads" [] ["group_id" "after" "limit"] '@(council/threads {:after 5 :limit 1})
    {:after 5 :limit 1} {:entries [] :after 5 :has_more false}]
   ["council.publish" ["content"] ["thread_id" "reply_to"] '@(council/publish "Checked." {:thread-id 1 :reply_to 3})
    {:content "Checked." :thread_id 1 :reply_to 3} {:entry_id 4}]
   ["council.read" [] ["after"] '@(council/read {:after 4}) {:after 4} {:entries []}]
   ["council.get" ["entry_id"] ["group_id"] '@(council/get 4 {:group-id "group"})
    {:entry_id 4 :group_id "group"} {:entry_id 4}]
   ["council.extend" ["session_id" "iterations"] [] '@(council/extend "child" 3)
    {:session_id "child" :iterations 3} [{:iteration_budget 10}]]
   ["council.grant" ["session_id" "files"] [] '@(council/grant "child" {:write ["src"]})
    {:session_id "child" :files {:write ["src"]}} [{:files {:write ["src"]}}]]
   ["council.deny" ["session_id" "reason"] [] '@(council/deny "child" "Done.")
    {:session_id "child" :reason "Done."} [{:status "running"}]]
   ["council.ask" ["question"] ["reply_timeout_s"] '@(council/ask "Ready?" {:reply-timeout-s 2})
    {:question "Ready?" :reply_timeout_s 2} "Yes."]
   ["council.ask_budget" ["iterations" "reason"] ["reply_timeout_s"] '@(council/ask_budget 2 "Test.")
    {:iterations 2 :reason "Test."} {:granted true}]
   ["council.ask_files" ["files" "reason"] [] '@(council/ask_files {:read ["test"]} "Check.")
    {:files {:read ["test"]} :reason "Check."} {:granted true}]
   ["council.result" ["text"] ["outcome"] '@(council/result "Checked." {:outcome "pass"})
    {:text "Checked." :outcome "pass"} {:text "Checked." :outcome "pass"}]])

(defn- coordination-rows [calls]
  (mapv (fn [[id required optional]]
          (assoc (first (service-rows [[id required optional "Run an admitted service."]])) :tool id))
        calls))

(defdescribe session-coordination
  (it "runs the fold hint and the shared prompt example in a fresh worker"
      (let [session (:session (json/parse-string (slurp "test/fixtures/legacy-session-runtime.json") true))
            hint (str/replace (get-in session [:presentation :fold_call]) "{scope}" "\"-t2/i3\"")
            guide (get-in session [:prompts :capabilities])
            example (second (re-find #"For example, `([^`]+)`" guide))]
        (with-worker
          (fn [host]
            (hello! host)
            (bind-tools! host 2 (coordination-rows [["session.fold_session" ["key"] ["gist"]]]) [])
            (doseq [[call source gist] [[1 hint "Replace this text with the facts to keep."]
                                        [2 example "Parser tests passed. Next check the CLI."]]]
              (eval! host (+ 2 call) source)
              (expect (= {:service "session.fold_session" :payload {:key "-t2/i3" :gist gist}}
                         (select-keys (next-frame! host) [:service :payload])))
              (host-reply! host {:id call :value "Folded."})
              (expect (= "Folded." (str/trim (get-in (second (eval-result! host)) [:value :stdout])))))
            (stop! host 5)))))

  (it "uses the declared services with the legacy history, fold, and Council names"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (coordination-rows coordination-calls) [])
          (eval! host 3 (pr-str (mapv #(nth % 3) coordination-calls)))
          (doseq [[i [id _ _ _ payload value]] (map-indexed vector coordination-calls)]
            (check-service! host (inc i) 3 id payload value))
          (expect (= (mapv peek coordination-calls) (get-in (next-frame! host) [:value :value])))
          (eval! host 4 "(try @(vis/read_session \"unrelated\") (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))")
          (let [id (inc (count coordination-calls))]
            (expect (= (service-call id 4 "read-session" {:target "unrelated"}) (next-frame! host)))
            (host-reply! host {:id id :error {:code "tool_disabled" :message "Read your parent only."}}))
          (expect (= "tool_disabled" (get-in (next-frame! host) [:value :value])))
          (stop! host 5))))

  (it "gives typed faults without a reverse call when a service is not available"
      (with-worker
        (fn [host]
          (hello! host)
          (let [calls '[@(council/run ["Check."]) @(council/changed {:after 1})
                        @(vis.ui/events "app") @(vis.ui/changed "app")
                        @(vis.ui/patch "app" {}) @(vis.ui/close "app")]
                checked (mapv (fn [call]
                                `(try ~call (catch ~'clojure.lang.ExceptionInfo e# (:code (ex-data e#))))) calls)]
            (expect (= (vec (repeat (count calls) "unavailable"))
                       (guest-block! host 2 (pr-str checked)))))
          (stop! host 3)))))

(def ^:private task-calls
  [["council.run" ["tasks"] [] '@(council/run ["Check."]) {:tasks ["Check."]} [{:id "a1"}]]
   ["council.changed" [] ["after"] '@(council/changed {:after 1}) {:after 1} {:entries []}]])

(defdescribe session-council-tasks
  (it "binds the Council Task services of the host and gives the fault back after their removal"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 (coordination-rows task-calls) [])
          (eval! host 3 (pr-str (mapv #(nth % 3) task-calls)))
          (doseq [[i [id _ _ _ payload value]] (map-indexed vector task-calls)]
            (check-service! host (inc i) 3 id payload value))
          (expect (= (mapv peek task-calls) (get-in (next-frame! host) [:value :value])))
          (bind-tools! host 4 [] (mapv first task-calls))
          (expect (= ["unavailable" "unavailable"]
                     (guest-block! host 5 (str "[(try @(council/run [\"Check.\"]) (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))"
                                               " (try @(council/changed {:after 1}) (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))]"))))
          (bind-tools! host 6 (coordination-rows task-calls) [])
          (stop! host 7)))))

(defdescribe council-task-handles
  (it "routes session Council Tasks and encodes a child reference on retry"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2
                       (coordination-rows (concat task-calls
                                                 [["session.task_operation" ["handle" "operation"] []]
                                                  ["session.task_wait" ["handles" "mode"] ["timeout_ms"]]])) [])
          (eval! host 3 (str "(let [[child] @(council/run [\"Check.\"]) "
                             "watch @(council/changed) "
                             "done (:done @(vis/wait-first [child watch] 500)) "
                             "[_] @(council/run [{:child child :task \"Again.\"}])] "
                             "[(get (first done) \"id\") @(vis/cancel child) "
                             "(contains? child \"restore_key\")])"))
          (let [child {:id "t1" :token "child-ticket"}]
            (check-service! host 1 3 "council.run" {:tasks ["Check."]}
                            {:__vis_subagent_tasks__ [{:id "t1" :restore_key "child-ticket"}]})
            (check-service! host 2 3 "council.changed" {}
                            {:__vis_host_task__ {:id "t2" :restore_key "watch-ticket"}})
            (check-service! host 3 3 "session.task_wait"
                            {:handles [child {:id "t2" :token "watch-ticket"}] :mode "first" :timeout_ms 500}
                            {:done [1] :pending [0]})
            (check-service! host 4 3 "council.run" {:tasks [{:child {:__vis_handle__ child} :task "Again."}]}
                            {:__vis_subagent_tasks__ []})
            (check-service! host 5 3 "session.task_operation" {:handle child :operation "cancel"} true))
          (expect (= ["t2" true false] (get-in (next-frame! host) [:value :value])))
          (stop! host 4)))))

(def ^:private mcp-tool
  (first (coordination-rows [["session.mcp_call" ["server"] ["tool" "arguments" "exact"]]])))

(defn- mcp-slots! [host id catalogs]
  (request! host {:id id :op "bind_data" :slots {:session_mcp_catalogs catalogs}})
  (expect (= {:id id :value nil} (next-frame! host))))

(defdescribe session-mcp
  (it "calls the admitted MCP service with exact aliases and a completed Task result"
      (with-worker
        (fn [host]
          (hello! host)
          (bind-tools! host 2 [mcp-tool] [])
          (mcp-slots! host 3 {"fixture-server" {:python_name "fixture_server"
                                                :catalog {:tool {:attributes {"echo_dash" "echo-dash"
                                                                              "echo_clash" "echo_clash"}}}}})
          (eval! host 4 (str "(def saved-echo fixture_server/echo_dash) "
                             "(def reply @(saved-echo {:message \"one\"})) "
                             "(let [catalog @(vis/mcp! 'fixture-server) "
                             "schema (vis/contract 'fixture_server/echo_dash) "
                             "second @(vis/mcp-call 'fixture_server \"echo-clash\" {\"hy-phen\" 1} {:message \"two\"}) "
                             "page @(vis/mcp-prompts 'fixture_server {:cursor \"next\"}) "
                             "prompt @(vis/mcp-prompt 'fixture-server \"greet\" {:message \"hi\"})] "
                             "[catalog (get schema \"type\") @(vis/result reply) @(vis/result second) "
                             "@(vis/result page) @(vis/result prompt) @(vis/cancel reply) "
                             "(count (:done @(vis/wait-first [reply second] 0))) "
                             "(some #{'fixture_server/echo_clash} (vis/tools))])"))
          (check-service! host 1 4 "session.mcp_call"
                          {:server "fixture-server" :tool "echo-dash" :exact true :arguments {:message "one"}} {:content ["one"]})
          (check-service! host 2 4 "session.mcp_call" {:server "fixture-server"}
                          {:tools [{:name "echo-dash" :description "Echo the message." :input_schema {:type "object"}}
                                   {:name "echo-clash"} {:name "echo_clash"}]})
          (check-service! host 3 4 "session.mcp_call"
                          {:server "fixture-server" :tool "echo-clash" :arguments {:hy-phen 1 :message "two"}} {:content ["two"]})
          (check-service! host 4 4 "session.mcp_call"
                          {:server "fixture-server" :tool "prompts/list" :arguments {:cursor "next"}} {:prompts []})
          (check-service! host 5 4 "session.mcp_call"
                          {:server "fixture-server" :tool "prompts/get" :arguments {:name "greet" :arguments {:message "hi"}}} {:messages []})
          (expect (= [["echo-dash" "echo-clash" "echo_clash"] "object" {:content ["one"]} {:content ["two"]}
                      {:prompts []} {:messages []} false 2 "fixture_server/echo_clash"]
                     (get-in (next-frame! host) [:value :value])))
          (expect (= ["reply" "saved-echo"] (->> (capture! host 5) :omissions keys (map name) sort vec)))
          (mcp-slots! host 6 {})
          (expect (= [nil "stale_binding" "unavailable"]
                     (guest-block! host 7 (str "[(resolve 'fixture_server/echo_dash) "
                                               "(try @(saved-echo) (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))) "
                                               "(try @(vis/mcp-call 'fixture_server \"echo-dash\") "
                                               "(catch clojure.lang.ExceptionInfo e (:code (ex-data e))))]"))))
          (stop! host 8)))))

(def ^:private legacy-from
  {:runtime_id "babashka" :format_id "vis-babashka-json" :format_version 1})

(defn- zip-bytes [files]
  (let [out (ByteArrayOutputStream.)]
    (with-open [zip (ZipOutputStream. out)]
      (.setLevel zip 0)
      (doseq [[name ^bytes raw] (sort-by key files)]
        (.putNextEntry zip (ZipEntry. ^String name))
        (.write zip raw)
        (.closeEntry zip)))
    (.toByteArray out)))

(defn- entries [^bytes raw]
  (with-open [zip (ZipInputStream. (ByteArrayInputStream. raw))]
    (loop [files {}]
      (if-let [entry (.getNextEntry zip)]
        (recur (assoc files (.getName entry) (.readAllBytes zip)))
        files))))

(defn- fixture-files []
  (let [files (entries (fs/read-all-bytes "test/fixtures/legacy-snapshot/checkpoint.zip"))
        catalog (json/parse-string (transfer/utf8 (get files "catalog.json")))
        prefix (str "revisions/" (get catalog "live") "/")]
    (into {} (keep (fn [[path raw]]
                     (when (str/starts-with? path prefix) [(subs path (count prefix)) raw]))) files)))

(defn- upload-state! [send! ^bytes raw]
  (doseq [offset (range 0 (alength raw) 786432)]
    (let [chunk (Arrays/copyOfRange raw (int offset) (int (min (alength raw) (+ (long offset) 786432))))]
      (expect (nil? (:error (send! {:op "state_chunk" :action "write" :offset offset
                                    :data (.encodeToString (Base64/getEncoder) chunk)}))))))
  (transfer/seal raw))

(defn- download-state! [send! {:keys [size] :as seal}]
  (let [out (ByteArrayOutputStream.)]
    (doseq [offset (range 0 size 786432)]
      (let [chunk (:value (send! {:op "state_chunk" :action "read" :offset offset :size (min (- (long size) (long offset)) 786432)}))]
        (record! "state_chunk_result" chunk)
        (expect (= offset (:offset chunk)))
        (.write out (.decode (Base64/getDecoder) ^String (:data chunk)))))
    (let [raw (.toByteArray out)]
      (expect (= seal (update-keys (transfer/seal raw) keyword)))
      raw)))

(defn- numbered [host id]
  #(state-request! host (assoc % :id (swap! id inc))))

(defn- change-digest [files]
  ;; The current compiled adapter writes SHA-256. Make a separate input with
  ;; the former digest type; do not change the recorded snapshot.
  (let [manifest (json/parse-string (transfer/utf8 (get files "manifest.json")))
        old (str (get-in manifest ["values" "nested" "digest"]) ".bin")
        checksum "072cf67791d8a178e2a9a472350c1764"
        raw (get files old)]
    (-> files
        (dissoc old)
        (assoc (str checksum ".bin") raw
               "manifest.json" (.getBytes (json/generate-string (assoc-in manifest ["values" "nested" "digest"] checksum))
                                          StandardCharsets/UTF_8)))))

(defdescribe session-migration
  (it "computes the legacy digest across the final block boundary"
      (doseq [[n expected] [[0 "cae66941d9efbd404e4d88758ea67670"] [127 "8a63b21987a64abd3af831a193427fec"] [128 "40d697295c01d2312035c1fa7d884b8d"] [129 "dcd04926f5dafbeb0bb326f1915d1066"] [257 "19b3536ca160c506b6ab48d4f0a87f3d"]]]
        (expect (= expected (transfer/hex (blake2b/digest (byte-array n)))))))

  (it "publishes a converter for the declared archive pins"
      (let [descriptor (json/parse-string (slurp "test/fixtures/legacy-session-runtime.json") true)
            pins (get-in descriptor [:session :state :migrates_from])]
        (expect (= 3 (count pins)))
        (with-worker
          (fn [host]
            (hello! host)
            (let [id (atom 1)
                  send! (numbered host id)
                  upload (upload-state! send! (zip-bytes (fixture-files)))
                  seal (:value (send! {:op "migrate_state" :from legacy-from :seal upload}))]
              (expect (contains? (entries (download-state! send! seal)) "manifest.json"))
              (stop! host (swap! id inc)))))))

  (it "converts a real compiled checkpoint and restores each value in a fresh worker"
      (let [files (fixture-files)
            manifest #(json/parse-string (transfer/utf8 (get % "manifest.json")))]
        (doseq [input [files (change-digest files)]]
          (let [converted
                (with-worker
                  (fn [host]
                    (hello! host)
                    (let [id (atom 1)
                          send! (numbered host id)
                          upload (upload-state! send! (zip-bytes input))
                          seal (:value (send! {:op "migrate_state" :from legacy-from :seal upload}))]
                      (record! "migrate_state_result" seal)
                      (let [raw (download-state! send! seal)]
                        (expect (nil? (guest-block! host (swap! id inc) "(ns-resolve *ns* 'greet)")))
                        (stop! host (swap! id inc))
                        raw))))
                output (entries converted)]
            (expect (= (dissoc (manifest output) "source") (select-keys (manifest files) ["values" "inventory" "omissions"])))
            (expect (= (vec (get files "helpers.clj")) (vec (get output "helpers.txt"))))
            (with-worker
              (fn [host]
                (hello! host)
                (let [id (atom 1)
                      send! (numbered host id)
                      seal (upload-state! send! converted)]
                  (expect (nil? (:error (send! {:op "restore_state" :seal seal}))))
                  (expect (= ["VIS" true true true true true]
                             (guest-block! host (swap! id inc)
                                           (str "[(greet \"vis\") "
                                                "(= scalars [nil true false 42 9007199254740993 42N 7/3 1.25M 0.5 :fixture/tag 'fixture/name \\newline \"Vis/☃\" "
                                                "#uuid \"00000000-0000-4000-8000-000000000001\" #inst \"2024-01-02T03:04:05.000Z\"]) "
                                                "(= nested {:items [(list 1 2) #{:a :b}]}) (= {:fixture true} (meta nested)) "
                                                "(= large (apply str (repeat 800000 \\x))) (nil? (ns-resolve *ns* 'omitted))]"))))
                  (stop! host (swap! id inc)))))))))

  (it "refuses unknown formats, invalid digests and missing or extra files without altering saved bytes"
      (let [path "test/fixtures/legacy-snapshot/checkpoint.zip"
            before (fs/read-all-bytes path)
            files (fixture-files)
            bin (first (filter #(str/ends-with? % ".bin") (keys files)))
            damaged (aclone ^bytes (get files bin))]
        (aset-byte damaged 0 (unchecked-byte (bit-xor 1 (aget damaged 0))))
        (with-worker
          (fn [host]
            (hello! host)
            (let [id (atom 1)
                  send! (numbered host id)]
              (doseq [[from archive expected]
                      [[(assoc legacy-from :format_id "other") files "unsupported_state_format"]
                       [(assoc legacy-from :format_version 2) files "unsupported_state_format"]
                       [legacy-from (assoc files bin damaged) "invalid_state"]
                       [legacy-from (dissoc files bin) "unknown_state_artifact"]
                       [legacy-from (assoc files "extra.txt" (byte-array 1)) "unknown_state_artifact"]]]
                (let [seal (upload-state! send! (zip-bytes archive))
                      migrate {:op "migrate_state" :from from :seal seal}]
                  (expect (= expected (get-in (send! migrate) [:error :code])))
                  (expect (= "invalid_state" (get-in (send! migrate) [:error :code])))
                  (expect (= "invalid_state" (get-in (send! {:op "state_chunk" :action "read" :offset 0 :size 1}) [:error :code])))))
              (stop! host (swap! id inc)))))
        (expect (Arrays/equals before (fs/read-all-bytes path))))))

(defdescribe runtime-prompt-rules
  (it "uses the session language and SDK discovery names in its prompt"
      (let [prompts (get-in (json/parse-string (slurp "test/fixtures/legacy-session-runtime.json")) ["session" "prompts"])
            text (str/join "\n" (vals prompts))]
        (expect (str/includes? text "runs Babashka in a sandbox"))
        (expect (str/includes? text "Use `(vis/defs)`"))
        (expect (nil? (re-find #"\b(?:await|asyncio|Path)\b|print\(" text))))))
