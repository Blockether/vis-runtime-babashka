(ns session-peer-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [session-tools :as tools]
            [session-wire :as wire]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]])
  (:import [java.io BufferedInputStream ByteArrayOutputStream OutputStream]
           [java.lang ProcessHandle]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(def limits
  {:frame_bytes 20971520 :depth 64 :source_inline_bytes 65536 :source_bytes 4194304
   :args_bytes 1048576 :tool_result_bytes 1048576 :pending_invokes 16
   :metadata_bytes 65536 :configure_bytes 262144 :display_bytes 65536 :state_bytes 268435456
   :output_bytes 8388608 :output_events 2048 :output_event_bytes 16384
   :pending_output_bytes 2097152 :inbound_work_bytes 33554432})

(def codec {:id "vis-babashka-data" :version 1})
(def chunk-bytes 65536)

(defn- awaited! [task & [timeout]]
  (try (let [value (deref task (or timeout 2500) ::timeout)]
         (when (= ::timeout value) (throw (ex-info "Peer timed out." {})))
         value)
       (finally (future-cancel task))))

(defn- with-peer
  ([test!] (with-peer test! {}))
  ([test! {:keys [home]}]
   (let [dir (fs/create-temp-dir {:prefix "vis-bb-peer-"})
         home-root (when home (str (fs/create-dirs (fs/file dir "home"))))
         package (System/getenv "VIS_BB_TEST_PACKAGE")
         root (str (fs/absolutize (or package "src")))
         exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
         argv (if package
                (let [descriptor (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)]
                  (mapv #(-> % (str/replace "${bb}" exe) (str/replace "${runtime_dir}" root))
                        (get-in descriptor [:commands :session])))
                [exe "--config" (str root "/bb.edn") "--classpath" root (str root "/session_peer.clj")])
         opts (cond-> {:dir (str dir) :err :string}
                home (assoc :extra-env {"HOME" home-root "USERPROFILE" home-root}))]
     (try (let [worker (process/process argv opts)]
            (with-open [in (BufferedInputStream. (:out worker))]
              (try (with-open [out (:in worker)]
                     (test! (cond-> {:out out :in in} home (assoc :home home-root))))
                   (catch Throwable e
                     (when-let [exit (deref worker 500 nil)]
                       (prn :peer-exit (:exit exit) :stderr (:err exit)))
                     (throw e))
                   (finally
                     ;; EOF lets a healthy peer exit before we close its read pipe.
                     (when-not (deref worker 1000 nil)
                       (process/destroy-tree worker)
                       @worker)))))
          (finally (fs/delete-tree dir))))))

(defn- send-raw! [^OutputStream out ^bytes raw]
  (.write out raw 0 (alength raw))
  (.flush out))

(defn- record! [definition frame]
  (when-let [path (System/getenv "VIS_SESSION_TEST_FRAMES")]
    (spit path (str (json/generate-string [(str "runtime-session/" definition) frame]) "\n") :append true)))

(defn- send-frame! [{:keys [out]} frame]
  (send-raw! out (.getBytes (str (json/generate-string frame) "\n") StandardCharsets/UTF_8)))

(defn- send! [host frame]
  (record! (or (:op frame) (cond (:error frame) "error_reply" (:value_blob frame) "invoke_blob_reply" :else "success_reply")) frame)
  (send-frame! host frame))

(defn- read-raw! [^BufferedInputStream in]
  (let [first (.read in)]
    (cond
      (neg? first) nil
      (zero? first) (let [h (ByteBuffer/wrap (.readNBytes in 12)) id (.getLong h) n (.getInt h)]
                      (expect (<= 0 n chunk-bytes))
                      (let [raw (.readNBytes in n)]
                        (expect (= n (alength raw)))
                        [id raw]))
      :else (let [raw (ByteArrayOutputStream.)]
              (.write raw first)
              (loop []
                (let [b (.read in)]
                  (cond (= b 10) (.toString raw "UTF-8")
                        (neg? b) (throw (ex-info "Incomplete control frame." {}))
                        :else (do (.write raw b) (recur)))))))))

(defn- receive! [{:keys [in startup]}]
  (when-let [line (awaited! (future (read-raw! in)) (when startup 10000))]
    (let [{:keys [op event error value] :as frame} (json/parse-string-strict line true)]
      (record! (or op event (cond error "error_reply"
                                  (:status value) "eval_reply"
                                  (:codec value) "hello_reply"
                                  (:omissions value) "capture_reply"
                                  (string? value) "cancel_reply"
                                  :else "ack")) frame)
      frame)))

(defn- exchange! [host frame]
  (send! host frame)
  (receive! host))

(defn- hello! [host & [overrides]]
  ;; A cold interpreter can take longer than a request under CPU pressure.
  (let [reply (exchange! (assoc host :startup true) {:id 1 :op "hello" :role "session" :protocol_version 2
                               :limits (merge limits overrides) :features ["unknown"]})]
    (expect (= 2 (get-in reply [:value :protocol_version])))
    (expect (= codec (get-in reply [:value :codec])))
    (expect (= [] (get-in reply [:value :features])))))

(def echo-tool {:id "echo" :path ["demo" "echo"] :is_built_in false
                :params [{:name "word" :kind "positional_or_keyword" :required true}]})

(def report-tool {:id "run_tests" :path ["demo" "run_tests"] :is_built_in false :params []})

(def lint-tool {:id "lint_code" :path ["demo" "lint_code"] :is_built_in false :params []})

(def report
  {"language" "python" "total" 128 "passed" 128 "failed" 0 "skipped" 0
   "duration_ms" 1842 "failures" [] "is_passed" true})

(def lint-report
  {"language" "python" "files" 41 "errors" 3 "warnings" 0 "is_clean" false
   "diagnostics" [{"path" "src/users.py" "line" 12 "column" 1 "level" "error" "rule" "F401"
                   "message" "os imported but unused" "count" 3
                   "also" [{"position" 1 "path" "src/api.py" "line" 8 "column" 1}
                           {"position" 2 "path" "src/auth.py" "line" 24 "column" 1}]}]})

(defn- configure! [host]
  (expect (= {:id 2 :value {}}
             (exchange! host {:id 2 :op "configure" :revision 1
                              :context {"cwd" "/test"} :tools [echo-tool]}))))

(defn- eval! [host id source]
  (send! host {:id id :op "eval" :revision 1 :source {:text source}}))

(defn- digest [^bytes raw]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest (MessageDigest/getInstance "SHA-256") raw))))

(defn- write-bulk! [{:keys [out]} id ^bytes raw]
  (let [length (alength raw)]
    (loop [offset 0]
      (let [n (min chunk-bytes (- length offset))
            b (doto (ByteBuffer/allocate (+ 13 n))
                (.put (byte 0)) (.putLong (long id)) (.putInt (int n)) (.put raw (int offset) (int n)))]
        (send-raw! out (.array b))
        (when (pos? n) (recur (+ offset n)))))))

(defn- read-bulk! [{:keys [in]} ident]
  (let [result (ByteArrayOutputStream.)]
    (loop []
      (let [[id ^bytes data] (awaited! (future (read-raw! in))) n (alength data)]
        (expect (= ident id))
        (if (zero? n)
          (.toByteArray result)
          (do (.write result data 0 n) (recur)))))))

(defdescribe session-platform
  (it "advertises the Windows session role"
      (let [root (or (System/getenv "VIS_BB_TEST_PACKAGE") ".")
            descriptor (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)]
        (expect (some #{"session"} (:roles descriptor)))
        (expect (not-any? #{"session"} (get-in descriptor [:platforms :windows-x64 :unavailable]))))))

(defdescribe session-peer
  (it "preserves hyphenated MCP keys alongside underscored parameters"
      (with-peer
        (fn [host]
          (hello! host)
          (let [tool {:id "server.list" :path ["server" "list_items"] :is_built_in false
                      :params [{:name "page_size" :kind "positional_or_keyword" :required true}
                               {:name "extra" :kind "var_keyword" :required false}]}]
            (expect (= {} (:value (exchange! host {:id 2 :op "configure" :revision 1
                                                   :context {"cwd" "/test"} :tools [tool]})))))
          (eval! host 3 "@(server/list_items {:page_size 5 \"page-size\" 10 :sort-by \"name\"})")
          (let [{:keys [id args]} (receive! host)]
            (expect (= {:page_size 5 :page-size 10 :sort-by "name"} args))
            (send! host {:id id :value "ok"}))
          (expect (= "ok" (get-in (receive! host) [:value :value]))))))

  (it "keeps positional arguments before rest arguments and a final option map"
      (with-peer
        (fn [host]
          (hello! host)
          (let [extra {:name "options" :kind "var_keyword" :required false}
                paths {:name "paths" :kind "var_positional" :required false}
                cwd {:name "cwd" :kind "keyword_only" :required false}]
            (expect (= {} (:value (exchange! host {:id 2 :op "configure" :revision 1
                                                   :context {"cwd" "/test"}
                                                   :tools [(update echo-tool :params conj extra)
                                                           (assoc report-tool :params [paths cwd])]})))))
          (eval! host 3 "(require '[clojure.repl :as r])
                         (assert (= '([word] [word opts]) (:arglists (meta #'demo/echo))))
                         (assert (= '([& paths]) (:arglists (meta #'demo/run_tests))))
                         (assert (re-find #\":cwd\" (r/source-fn 'demo/run_tests)))")
          (expect (= "ok" (get-in (receive! host) [:value :status]))))))

  (it "shows the current tool declaration through source and doc"
      (with-peer
        (fn [host]
          (hello! host)
          (doseq [rev [1 2]]
            (let [tool (if (= rev 1)
                         (assoc echo-tool :doc "Echo text.")
                         (assoc echo-tool :params [{:name "cwd" :kind "keyword_only" :required true}]))]
              (expect (= {} (:value (exchange! host {:id (* 2 rev) :op "configure" :revision rev
                                                     :context {"cwd" "/test"} :tools [tool]}))))
              (send! host {:id (inc (* 2 rev)) :op "eval" :revision rev
                           :source {:text "(require '[clojure.repl :as r])
                                           (alias 'd 'demo)
                                           (let [s (r/source-fn 'd/echo)]
                                             (assert (= s (r/source-fn 'demo/echo)))
                                             (assert (seq (:arglists (meta #'demo/echo))))
                                             (assert (r/source-fn 'vis/defs))
                                             (assert (r/source-fn 'vis/cancel))
                                             (assert (r/source-fn 'gather))
                                             (assert (nil? (r/source-fn 'demo/missing)))
                                             (r/source d/echo))"}})
              (let [text (:text (receive! host))]
                (expect (str/includes? (or text "") "demo/echo"))
                (expect (= (= 1 rev) (str/includes? (or text "") "Echo text.")))
                (expect (= (= 2 rev) (str/includes? (or text "") ":cwd"))))
              (expect (= "ok" (get-in (receive! host) [:value :status]))))))))

  (it "keeps both raw Java output and guest output off the protocol pipe"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(.println System/out \"not a frame\") (println \"guest\") nil")
          (expect (= (str "guest" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (expect (= {:id 4 :value {}} (exchange! host {:id 4 :op "shutdown"})))
          (expect (nil? (receive! host))))))

  (it "does not count the joined eval thread as background work"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (doseq [id (range 3 35)]
            (eval! host id (str id))
            (expect (= ["ok" true id] ((juxt :status :reusable :value) (:value (receive! host)))))))))

  (it "forwards output from a joined future"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "@(future (println :worker) 7)")
          (let [frame (receive! host)]
            (expect (= (str ":worker" (System/lineSeparator)) (:text frame)))
            (when (:event frame)
              (expect (= 7 (get-in (receive! host) [:value :value]))))))))

  (it "keeps a peer that ran a future and a pmap"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (doseq [[id source value] [[3 "(let [task (future 7)] @task)" 7]
                                     [4 "(vec (pmap inc [1 2 3]))" [2 3 4]]]]
            (eval! host id source)
            (expect (= ["ok" true value] ((juxt :status :reusable :value) (:value (receive! host)))))))))

  (it "keeps a peer after the JDK process reaper started"
      ;; A JDK process spawn stands in for a library that starts an outside process:
      ;; its reaper thread stays parked and runs no guest code.
      {:skip (when (fs/windows?) "The Windows process reaper thread ends with its process.")}
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(-> (.exec (Runtime/getRuntime) (into-array String [\"true\"])) (.waitFor))")
          (expect (= ["ok" true 0] ((juxt :status :reusable :value) (:value (receive! host))))))))

  (it "delivers the shutdown reply before EOF even when the host reads later"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (send! host {:id 3 :op "shutdown"})
          (Thread/sleep 100)
          (expect (= {:id 3 :value {}} (receive! host)))
          (expect (nil? (receive! host))))))

  (it "streams large tool arguments and results over the same pipes"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(count @(demo/echo (apply str (repeat 70000 \"x\"))))")
          (let [{:keys [id args_blob]} (receive! host)]
            (expect (some? args_blob))
            (let [raw (read-bulk! host id)
                  result (.getBytes (json/generate-string (apply str (repeat 70000 "y"))) StandardCharsets/UTF_8)]
              (expect (= args_blob {:bytes (alength ^bytes raw) :sha256 (digest raw)}))
              (expect (= 70000 (count (get (json/parse-string (String. ^bytes raw StandardCharsets/UTF_8)) "word"))))
              (send! host {:id id :value_blob {:bytes (alength result) :sha256 (digest result)}})
              (write-bulk! host id result)
              (expect (= 70000 (get-in (receive! host) [:value :value]))))))))

  (it "binds MCP tools natively past the metadata limit"
      (with-peer
        (fn [host]
          (hello! host)
          (let [doc (str "Fetch messages.\n\n" (apply str (repeat 2000 "x")))
                tools (conj (vec (for [n (range 60)]
                                   {:id (str "imcp.tool_" n) :path ["imcp" (str "tool_" n)] :is_built_in false
                                    :params [] :doc doc}))
                            {:id "imcp.messages_fetch" :path ["imcp" "messages_fetch"] :is_built_in false :doc doc
                             :params [{:name "chat" :kind "positional_or_keyword" :required true}]})]
            (expect (= {:id 2 :value {}}
                       (exchange! host {:id 2 :op "configure" :revision 1
                                        :context {"cwd" "/test"} :tools tools}))))
          (eval! host 3 "@(imcp/messages_fetch \"c1\")")
          (let [{:keys [id tool args]} (receive! host)]
            (expect (= ["imcp.messages_fetch" {:chat "c1"}] [tool args]))
            (send! host {:id id :value "ok"}))
          (expect (= "ok" (get-in (receive! host) [:value :value]))))))

  (it "queues calls past the pending limit until a reply frees a slot"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(apply gather (map #(demo/echo (str %)) (range 20)))")
          (let [first-calls (vec (repeatedly 16 #(receive! host)))]
            (expect (every? #(= "invoke" (:op %)) first-calls))
            (doseq [{:keys [id args]} first-calls] (send! host {:id id :value (:word args)}))
            (doseq [{:keys [id args op]} (repeatedly 4 #(receive! host))]
              (expect (= "invoke" op))
              (send! host {:id id :value (:word args)})))
          (expect (= (mapv str (range 20)) (get-in (receive! host) [:value :value]))))))

  (it "takes @ and gather for each call, also when its result needs no wait"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 (str "[@\"text\" @{:a 1} @(delay 2) (deref (promise) 1 :late)"
                             " (gather \"text\" (demo/echo \"a\") (delay 3))]"))
          (let [{:keys [id args]} (receive! host)]
            (send! host {:id id :value (:word args)}))
          (expect (= ["text" {:a 1} 2 "late" ["text" "a" 3]]
                     (get-in (receive! host) [:value :value]))))))

  (it "installs tools, runs eager calls in parallel, and fences both output streams"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 (str "(def saved 7)\n(println \"hé\")\n"
                             "(binding [*out* *err*] (println \"warning\"))\n"
                             "(gather (demo/echo \"a\") (demo/echo \"b\"))"))
          (let [frames (repeatedly 4 #(receive! host))
                invokes (filterv :op frames)
                output (filterv :event frames)]
            (expect (= [{:eval 3 :revision 1 :tool "echo" :args {:word "a"}}
                        {:eval 3 :revision 1 :tool "echo" :args {:word "b"}}]
                       (mapv #(dissoc % :op :id) invokes)))
            (expect (= [[1 "stdout" (str "hé" (System/lineSeparator))]
                        [2 "stderr" (str "warning" (System/lineSeparator))]]
                       (mapv (juxt :seq :stream :text) output)))
            (doseq [{:keys [id args]} (reverse invokes)] (send! host {:id id :value (:word args)})))
          (expect (= {:status "ok" :reusable true :last_seq 2 :truncated false :value ["a" "b"]}
                     (dissoc (:value (receive! host)) :display)))
          (eval! host 4 "[saved (get vis/ctx \"cwd\")]")
          (expect (= [7 "/test"] (get-in (receive! host) [:value :value])))
          (expect (= {:id 5 :value {}} (exchange! host {:id 5 :op "shutdown"})))
          (expect (nil? (receive! host))))))

  (it "prints a language report short and keeps every key"
      (with-peer
        (fn [host]
          (hello! host)
          (expect (= {:id 2 :value {}}
                     (exchange! host {:id 2 :op "configure" :revision 1 :context {"cwd" "/test"}
                                      :tools [report-tool lint-tool]})))
          (eval! host 3 "(def out (gather (demo/run_tests) (demo/lint_code))) out")
          (let [[test-call lint-call] [(receive! host) (receive! host)]]
            (expect (= ["run_tests" "lint_code"] (mapv :tool [test-call lint-call])))
            (send! host {:id (:id test-call) :value report})
            (send! host {:id (:id lint-call) :value lint-report}))
          (let [{:keys [value]} (receive! host)]
            (expect (= "ok" (:status value)))
            ;; The value is the data that the host sent.
            (expect (= (json/parse-string (json/generate-string [report lint-report]) true)
                       (:value value)))
            ;; A nested report prints its first line only.
            (expect (= "[128 passed · 1.84s 3 errors · 41 files]" (:display value))))
          (eval! host 4 "(println out) (get (first out) \"passed\")")
          (let [frames (loop [frames []]
                         (let [frame (receive! host)]
                           (if (= 4 (:id frame)) {:output frames :result frame}
                               (recur (conj frames frame)))))]
            (expect (= (str "[128 passed · 1.84s 3 errors · 41 files]" (System/lineSeparator))
                       (apply str (map :text (:output frames)))))
            (expect (= [128 true] ((juxt :value :reusable) (:value (:result frames))))))
          (eval! host 5 "(println (first out))")
          (expect (= (str "128 passed · 1.84s" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (expect (= {:id 6 :value {}} (exchange! host {:id 6 :op "shutdown"})))
          (expect (nil? (receive! host))))))

  (it "wakes a targeted promise wait and reuses the namespace only after unwind"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(def retained 9) @(demo/echo \"blocked\")")
          (let [{call :id} (receive! host)]
            (expect (= "already_done" (:value (exchange! host {:id 4 :op "interrupt" :eval 2 :reason "user"}))))
            (send! host {:id 5 :op "interrupt" :eval 3 :reason "user"})
            (loop [seen #{}]
              (when-not (= seen #{:ack :cancel :terminal})
                (let [{:keys [op id value] :as frame} (receive! host)]
                  (cond
                    (= "invoke_cancel" op)
                    (do (expect (= call (:call frame)))
                        (send! host {:id call :error {:code "cancelled" :message "Cancelled."}})
                        (send! host {:id id :value "accepted"})
                        (recur (conj seen :cancel)))
                    (= id 5) (do (expect (= "accepted" value)) (recur (conj seen :ack)))
                    (= id 3) (do (expect (= ["interrupted" true] ((juxt :status :reusable) value)))
                                 (recur (conj seen :terminal)))
                    :else (throw (ex-info "Unexpected interrupt frame." frame)))))))
          (eval! host 6 "retained")
          (expect (= 9 (get-in (receive! host) [:value :value]))))))

  (it "retires a tight CPU loop that does not unwind"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(println \"running\") (loop [i 0] (recur (unchecked-inc i)))")
          (expect (= (str "running" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "accepted" (:value (exchange! host {:id 4 :op "interrupt" :eval 3 :reason "deadline"}))))
          (expect (= ["interrupted" false] ((juxt :status :reusable) (:value (receive! host)))))
          (expect (nil? (receive! host))))))

  (it "retires a peer with native background work still running"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 (str "(let [started (promise) worker (Thread. (fn [] (deliver started true) (Thread/sleep 60000)))] "
                             "(.setDaemon worker true) (.start worker) @started) nil"))
          (let [{:keys [reusable fault]} (:value (receive! host))]
            (expect (false? reusable))
            (expect (= "background_work" (:code fault))))
          (expect (nil? (receive! host))))))

  (it "retires a peer whose future still runs on a warm pool"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(let [task (future 1)] @task)")
          (expect (= ["ok" true 1] ((juxt :status :reusable :value) (:value (receive! host)))))
          (eval! host 4 (str "(let [started (promise) "
                             "worker (future (deliver started true) (Thread/sleep 60000))] @started) nil"))
          (let [{:keys [reusable fault]} (:value (receive! host))]
            (expect (false? reusable))
            (expect (= "background_work" (:code fault))))
          (expect (nil? (receive! host))))))

  (it "captures only tagged data and restores it in a fresh peer"
      (let [raw (with-peer
                  (fn [host]
                    (hello! host)
                    (configure! host)
                    (eval! host 3 "(def saved {:key #{1/3 3N}}) (defn step [x] (str x)) nil")
                    (expect (= "ok" (get-in (receive! host) [:value :status])))
                    (send! host {:id 4 :op "capture" :sink {:max_bytes 4096}})
                    (let [raw (read-bulk! host 4)]
                      (expect (= [] (get-in (receive! host) [:value :omissions])))
                      raw)))]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (write-bulk! host 3 raw)
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 "[(= saved {:key #{1/3 3N}}) (step :kept)]")
            (expect (= [true ":kept"] (get-in (receive! host) [:value :value])))))))

  (it "does not replay computed imports or superseded definitions"
      (let [raw (with-peer
                  (fn [host]
                    (hello! host)
                    (configure! host)
                    (eval! host 3 "(defn answer [] :old) (def answer (+ 20 22)) (require (do (identity :once) 'clojure.string)) nil")
                    (expect (= "ok" (get-in (receive! host) [:value :status])))
                    (send! host {:id 4 :op "capture" :sink {:max_bytes 4096}})
                    (let [raw (read-bulk! host 4)]
                      (receive! host)
                      raw)))]
        (expect (not (str/includes? (String. ^bytes raw StandardCharsets/UTF_8) "definition")))))

  (it "keeps a require and a helper across a checkpoint and replays no side effect"
      (let [probe (str (fs/create-temp-file {:prefix "vis-bb-probe-"}))
            source (str "(import java.time.Instant) (require '[clojure.string :as str]) "
                        "(defn shout [s] (str/upper-case s)) "
                        "(def launched (do (spit " (pr-str probe) " \"one\" :append true) :ready)) nil")
            raw (with-peer
                  (fn [host]
                    (hello! host)
                    (configure! host)
                    (eval! host 3 source)
                    (expect (= "ok" (get-in (receive! host) [:value :status])))
                    (expect (= "one" (slurp probe)))
                    (send! host {:id 4 :op "capture" :sink {:max_bytes 65536}})
                    (let [raw (read-bulk! host 4)]
                      (expect (= [] (get-in (receive! host) [:value :omissions])))
                      raw)))]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (write-bulk! host 3 raw)
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 (str "[(shout \"ok\") (str Instant) launched (slurp " (pr-str probe) ")]"))
            (expect (= ["OK" "class java.time.Instant" "ready" "one"] (get-in (receive! host) [:value :value])))))))

  (it "skips a helper that needs an unsaved value and keeps the session usable"
      (let [raw (with-peer
                  (fn [host]
                    (hello! host)
                    (configure! host)
                    (eval! host 3 "(def live (atom 0)) (defn bump [] (swap! live inc)) (defn hello [] :ok) nil")
                    (expect (= "ok" (get-in (receive! host) [:value :status])))
                    (send! host {:id 4 :op "capture" :sink {:max_bytes 65536}})
                    (let [raw (read-bulk! host 4)]
                      (expect (= ["live"] (mapv :name (get-in (receive! host) [:value :omissions]))))
                      raw)))]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (write-bulk! host 3 raw)
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 "[(hello) (bound? (resolve 'bump))]")
            (expect (= ["ok" false] (get-in (receive! host) [:value :value])))))))

  (it "fails gather promptly when a later call errors, and cancels its blocked sibling"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(gather (demo/echo \"slow\") (demo/echo \"fails\"))")
          (let [{slow :id} (receive! host)
                {fails :id} (receive! host)]
            (send! host {:id fails :error {:code "tool_failed" :message "Failed."}})
            (let [{:keys [id call op]} (receive! host)]
              (expect (= ["invoke_cancel" slow] [op call]))
              (send! host {:id id :value "accepted"})
              (send! host {:id slow :error {:code "cancelled" :message "Cancelled."}}))
            (expect (= "tool_failed" (get-in (receive! host) [:value :fault :code])))))))

  (it "binds the full snapshot and replaces only the explicitly granted paths"
      (with-peer
        (fn [host]
          (hello! host)
          (let [context {"session" {"id" "example" "root" "project"}
                         "apps" {} "shells" {} "extensions" {"example" {"future" [1 2]}}
                         "filesystem" {"project" {"path" "/project" "description" "Checkout"}
                                       "lib" {"path" "/lib"}
                                       "private" {"path" "/private"}}
                         "access" {"filesystem" {"project" "read-write" "lib" "read-only"}}}]
            (expect (= {:id 2 :value {}}
                       (exchange! host {:id 2 :op "configure" :revision 1 :context context :tools []})))
            (eval! host 3 (str "[(= vis/ctx " (pr-str context) ") vis/roots]"))
            (expect (= [true {:project "/project" :lib "/lib"}] (get-in (receive! host) [:value :value])))
            (expect (= {:id 4 :value {}}
                       (exchange! host {:id 4 :op "configure" :revision 2
                                        :context {"cwd" "/private"} :tools []})))
            (send! host {:id 5 :op "eval" :revision 2 :source {:text "[(contains? vis/ctx \"access\") vis/roots]"}})
            (expect (= [false {}] (get-in (receive! host) [:value :value]))))
          (expect (= {:id 6 :value {}} (exchange! host {:id 6 :op "shutdown"}))))))

  (it "rejects malformed grants before changing context, paths, tools or revision"
      (with-peer
        (fn [host]
          (hello! host)
          (let [base {"session" {"id" "example"} "apps" {} "shells" {} "extensions" {}
                      "filesystem" {"lib" {"path" "/lib"}}
                      "access" {"filesystem" {"lib" "read-only"}}}
                cases [[["filesystem"] []]
                       [["access"] false]
                       [["access" "filesystem"] nil]
                       [["access" "filesystem"] []]
                       [["access" "filesystem" "lib"] "wrong"]
                       [["access" "filesystem" "missing"] "read-only"]
                       [["filesystem" "lib"] nil]
                       [["filesystem" "lib" "path"] 1]
                       [["filesystem" "lib" "path"] "relative"]
                       [["filesystem" "lib" "path"] "/bad\u0000path"]]
                blank-id {"filesystem" {" " {"path" "/lib"}} "access" {"filesystem" {" " "read-write"}}}]
            (expect (= {:id 2 :value {}}
                       (exchange! host {:id 2 :op "configure" :revision 1 :context base :tools [echo-tool]})))
            (doseq [[i context] (map-indexed vector (cons blank-id (map #(apply assoc-in base %) cases)))]
              ;; Malformed inputs are not valid wire examples. Record the rejection.
              (send-frame! host {:id (+ i 3) :op "configure" :revision 2 :context context :tools []})
              (expect (= "invalid_context" (get-in (receive! host) [:error :code])) (pr-str context)))
            (eval! host 20 (str "[(= vis/ctx " (pr-str base) ") vis/roots (fn? demo/echo)]"))
            (expect (= [true {:lib "/lib"} true] (get-in (receive! host) [:value :value])))
            (expect (= {:id 21 :value {}}
                       (exchange! host {:id 21 :op "configure" :revision 2 :context {"cwd" "/test"} :tools []}))))
          (expect (= {:id 22 :value {}} (exchange! host {:id 22 :op "shutdown"}))))))

  (it "grants nothing to a context without a filesystem"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "[(into {} vis/roots) (get vis/ctx \"cwd\")]")
          (expect (= [{} "/test"] (get-in (receive! host) [:value :value])))
          (expect (= {:id 4 :value {}} (exchange! host {:id 4 :op "shutdown"}))))))

  (it "rejects a configure collision whole and fences stale stubs after a later configure"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(def old demo/echo) nil")
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (let [configure {:id 4 :op "configure" :revision 2 :context {"cwd" "/new"}}
                collision (assoc echo-tool :id "x" :path ["vis" "ctx"])]
            (expect (= "binding_collision"
                       (get-in (exchange! host (assoc configure :tools [collision])) [:error :code])))
            (eval! host 5 "(get vis/ctx \"cwd\")")
            (expect (= "/test" (get-in (receive! host) [:value :value])))
            (expect (= {} (:value (exchange! host (assoc configure :id 6 :tools [echo-tool]))))))
          (send! host {:id 7 :op "eval" :revision 2 :source {:text "(old \"stale\")"}})
          (expect (= "stale_binding" (get-in (receive! host) [:value :fault :code]))))))

  (it "clips output by UTF-8 bytes with no sequence gaps and emits a structured error span"
      (with-peer
        (fn [host]
          (hello! host {:output_event_bytes 5 :output_events 2})
          (configure! host)
          (eval! host 3 "(print \"ééééé\")\n(throw (ex-info \"bad\" {}))")
          (expect (= [[1 "éé"] [2 "éé"]] (mapv (juxt :seq :text) [(receive! host) (receive! host)])))
          (let [{:keys [status truncated last_seq fault]} (:value (receive! host))]
            (expect (= ["error" true 2] [status truncated last_seq]))
            (expect (= "eval_error" (:code fault)))
            (expect (= 21 (get-in fault [:span :start])))))))

  (it "names the error and the place in this block that failed"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(defn old [x]\n  (nth x 9)) nil")
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (doseq [[id source message failed]
                  [[4 "(def é 1)\n(let [a 1\n      b (nth [a] 3)]\n  b)"
                    "IndexOutOfBoundsException" "(nth [a] 3)"]
                   [5 "(defn f [x]\n  (/ x 0))\n(def y (f 1))" "ArithmeticException: Divide by zero" "(/ x 0)"]
                   ;; The span is the call in this block. The test of `:outside` is below.
                   [6 "(def z\n  (old [1]))" "IndexOutOfBoundsException" "(def z\n  (old [1]))"]
                   [7 "(let [a 1]\n  @(future (/ a 0)))" "ArithmeticException: Divide by zero" "(/ a 0)"]
                   [8 "(do\n  (throw (ex-info \"bad\" {})))" "bad" "(throw (ex-info \"bad\" {}))"]
                   [9 "(def ok 1)\n(let [a 1]\n  (missing a))" "Unable to resolve symbol: missing" "(missing a)"]
                   [10 "(def ok 1)\n(let [a 1\n      b (+ a 1]\n  b)"
                    "Unmatched delimiter: ], expected: ) to match ( at [3 9]" "(+ a 1]"]
                   [11 "(def ok 1)\n(let [a 1]\n  (assert (= a 2)))"
                    "AssertionError: Assert failed: (= a 2)" "(let [a 1]\n  (assert (= a 2)))"]
                   ;; The place depends on where the stack ends.
                   [12 "(defn r [x] (inc (r x)))\n(r 1)" "StackOverflowError" nil]
                   [13 "(let [a 1]\n  (try (/ a 0) (catch Exception e (throw (ex-info (str (class e)) {})))))"
                    "class java.lang.ArithmeticException"
                    "(throw (ex-info (str (class e)) {}))"]]]
            (eval! host id source)
            (let [{:keys [status fault]} (:value (receive! host))
                  {:keys [start end]} (:span fault)]
              (expect (= ["error" "eval_error" message] [status (:code fault) (:message fault)]))
              (expect (= failed (when (and end failed)
                                  (String. (java.util.Arrays/copyOfRange (.getBytes ^String source "UTF-8")
                                                                         (int start) (int end))
                                           "UTF-8")))))))))

  (it "names the line of a project file that failed"
      (let [dir (fs/create-temp-dir {:prefix "vis fault"})
            path (fn [name text] (let [file (str (fs/path dir name))] (spit file text) file))
            helper (path "helper.clj" "(defn inner [row]\n  (let [v (nth row 9)]\n    v))\n(defn outer [row]\n  (inner row))\n")
            broken (path "broken.clj" "(def a 1)\n(def b (inc 1]\n")]
        (try
          (with-peer
            (fn [host]
              (hello! host)
              (configure! host)
              (eval! host 3 (str "(load-file " (pr-str helper) ") nil"))
              (expect (= "ok" (get-in (receive! host) [:value :status])))
              (eval! host 4 "(defn old [x]\n  (nth x 9)) nil")
              (expect (= "ok" (get-in (receive! host) [:value :status])))
              (doseq [[id source message outside]
                      [[5 "(outer [1])" "IndexOutOfBoundsException"
                        {:path helper :text "(defn inner [row]\n  (let [v (nth row 9)]\n    v))" :start_line 1 :line 2}]
                       [6 (str "(load-file " (pr-str broken) ")")
                        "Unmatched delimiter: ], expected: ) to match ( at [2 8]"
                        {:path broken :text "(def b (inc 1]" :start_line 2 :line 2}]
                       ;; A helper of an earlier block has no path.
                       [7 "(old [1])" "IndexOutOfBoundsException"
                        {:name "old" :text "(defn old [x]\n  (nth x 9))" :start_line 1 :line 2}]
                       ;; Data of the user is not a place.
                       [8 (str "(throw (ex-info \"bad\" " (pr-str {:file helper :line 1}) "))") "bad" nil]]]
                (eval! host id source)
                (let [fault (get-in (receive! host) [:value :fault])]
                  (expect (some? (:span fault)))
                  (expect (= [message outside] ((juxt :message :outside) fault)))))))
          (finally (fs/delete-tree dir)))))

  (it "refuses an oversize chunk from its header alone"
      (let [path (System/getenv "VIS_SESSION_PIPE_FIXTURE")
            hex (if path (:oversize_header_hex (json/parse-string (slurp path) true))
                    "00000000000000000400010001")
            header (byte-array (map #(unchecked-byte (Integer/parseInt % 16)) (re-seq #".." hex)))]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 4 :op "restore" :codec codec
                         :source {:bytes 70000 :sha256 (digest (byte-array 70000))}})
            (send-raw! (:out host) header)
            (expect (nil? (receive! host)))))))

  (it "verifies blob digest and exact size before eval or restore"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (let [raw (.getBytes "(+ 4 5)" StandardCharsets/UTF_8)
                source {:bytes (alength raw) :sha256 (digest raw)}]
            (send! host {:id 3 :op "eval" :revision 1 :source {:blob source}})
            (write-bulk! host 3 raw)
            (expect (= 9 (get-in (receive! host) [:value :value]))))))
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (send! host {:id 3 :op "restore" :codec codec :source {:bytes 3 :sha256 (digest (byte-array 3))}})
          (write-bulk! host 3 (byte-array 2))
          (expect (= "invalid_blob" (get-in (receive! host) [:error :code])))
          (expect (nil? (receive! host))))))

  (it "rejects duplicate JSON keys before dispatch"
      (with-peer
        (fn [host]
          (hello! host)
          (send-raw! (:out host) (.getBytes "{\"id\":2,\"id\":3,\"op\":\"shutdown\"}\n" StandardCharsets/UTF_8))
          (expect (nil? (receive! host)))))))

(def shell-verb (if (str/starts-with? (System/getProperty "os.name") "Windows") "powershell" "bash"))

(def shell-tools
  (mapv (fn [[part & params]]
          {:id (str shell-verb part) :path [(str shell-verb part)] :is_built_in true
           :params (mapv #(hash-map :name % :kind "positional_or_keyword" :required true) params)})
        [["" "options"] ["_wait" "handles" "timeout"]
         ["_operation" "handle" "operation" "options"]]))

(defn- configure-shell! [host id revision tools]
  (expect (= {:id id :value {}}
             (exchange! host {:id id :op "configure" :revision revision :context {"cwd" "/test"} :tools tools}))))

(defn- tool-reply! [host tool value]
  (let [frame (receive! host)]
    (expect (= ["invoke" tool] ((juxt :op :tool) frame)))
    (send! host {:id (:id frame) :value value})
    (:args frame)))

(defn- shell-reply! [host part value]
  (tool-reply! host (str shell-verb part) value))

(defdescribe session-processes
  (it "runs the prompt's Council example through both binding types"
      (let [root (or (System/getenv "VIS_BB_TEST_PACKAGE") ".")
            descriptor (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)
            lead (get-in descriptor [:session :presentation :guides :council_lead])
            recipe (some #(when (str/starts-with? % "(def kids ") %) (str/split lead #"`"))
            tool (fn [id params]
                   {:id id :path (str/split id #"\.") :is_built_in (= id "task.wait")
                    :params (mapv #(hash-map :name % :kind "positional_or_keyword" :required true) params)})]
        (expect (string? recipe))
        (with-peer
          (fn [host]
            (hello! host)
            (configure-shell! host 2 1 [(tool "council.run" ["tasks"]) (tool "task.wait" ["handles" "mode"])])
            (eval! host 3 (str recipe " (task/wait kids \"one\")"))
            (let [request (receive! host)]
              (expect (= "council.run" (:tool request)))
              (expect (every? #(not (str/blank? (:title %))) (get-in request [:args :tasks])))
              (send! host {:id (:id request) :value [{:id "a1" :token "t"}]}))
            (expect (= {:handles [{:id "a1" :token "t"}] :mode "one"}
                       (tool-reply! host "task.wait" {:done [0] :pending [] :outcomes [{:state "done"}]})))
            (expect (= "ok" (get-in (receive! host) [:value :status])))))))

  (it "routes both shell namespaces and derefable processes through session shell tasks"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (doseq [[i source] (map-indexed vector
                                '[(babashka.process/sh ["test-command" "argument with spaces"])
                                  (babashka.process/shell ["test-command" "argument with spaces"] {:out :string :err :string :continue true})
                                  (clojure.java.shell/sh "test-command" "argument with spaces")
                                  @(babashka.process/$ {:out :string :err :string} test-command "argument with spaces")
                                  @(babashka.process/process ["test-command" "argument with spaces"] {:out :string :err :string})])]
            (eval! host (+ 3 i) (pr-str (list 'select-keys source [:exit :out :err])))
            (let [handle {:id "owned" :token "secret"}
                  start (shell-reply! host "" (assoc handle :snapshot {:status "running" :pid 431}))]
              (expect (= ["test-command" "argument with spaces"] (get-in start [:options :argv])))
              (expect (= [handle] (:handles (shell-reply! host "_wait"
                                               {:finished [{:snapshot {:status "exited" :pid 431 :exit 7
                                                                       :stdout "partial" :stdout_omitted_chars 8
                                                                       :stderr "error"}}]}))))
              (expect (= {:handle handle :operation "read_text"
                          :options {:stream "stdout" :offset 0 :limit 262144}}
                         (shell-reply! host "_operation" {:text "complete stdout" :next 15 :size 15})))
              (expect (= {:exit 7 :out "complete stdout" :err "error"}
                         (get-in (receive! host) [:value :value]))))))))

  (it "writes to the owned task input and closes it before waiting"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (eval! host 3 (pr-str '(let [p (babashka.process/process ["test-command"] {:err :out})]
                                     (with-open [in (:in p)]
                                       (.write in 195) (.write in 169)
                                       (with-open [w (clojure.java.io/writer in)] (.write w "input")))
                                     [(:pid p) (:exit @p) (slurp (:out p))])))
          (let [handle {:id "owned" :token "secret"}]
            (expect (true? (get-in (shell-reply! host "" (assoc handle :snapshot {:status "running" :pid 431}))
                                   [:options :is_stdin_open])))
            (doseq [[text last?] [["é" false] ["input" false] ["" true]]]
              (expect (= {:handle handle :operation "send" :options {:text text :is_enter false :is_last last?}}
                         (shell-reply! host "_operation" {}))))
            (expect (= [handle] (:handles (shell-reply! host "_wait"
                                             {:finished [{:snapshot {:status "exited" :exit 0 :stdout "comb" :stderr "ined"}}]}))))
            ;; Only the bytes of the merged stream keep the order of both. A character can cross two pages.
            (doseq [[offset raw eof?] [[0 [195] false] [1 [169 33] true]]]
              (expect (= {:handle handle :operation "read_bytes" :options {:stream "out" :offset offset}}
                         (shell-reply! host "_operation"
                                       {:base64 (.encodeToString (java.util.Base64/getEncoder)
                                                                 (byte-array (map unchecked-byte raw)))
                                        :next (+ offset (count raw)) :eof eof?}))))
            (expect (= [431 0 "é!"] (let [reply (receive! host)] (or (get-in reply [:value :value]) reply))))))))

  (it "keeps repeated starts separate and cancels only the chosen task"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (eval! host 3 (pr-str '(let [opts {:dir "some-dir" :env {:TEST "yes"} :in "null"}
                                       a (babashka.process/process ["test-command"] opts)
                                       b (babashka.process/process ["test-command"] opts)]
                                   (babashka.process/destroy-tree b)
                                   [(:pid a) (:pid b)])))
          (let [start (fn [id pid]
                        (:options (shell-reply! host ""
                                                {:id id :token id :snapshot {:status "running" :pid pid}})))
                a (start "first" 431)
                b (start "second" 432)]
            (expect (= ["test-command"] (:argv a) (:argv b)))
            (expect (not (or (:id a) (:id b))))
            (expect (= {:cwd "some-dir" :env {:TEST "yes"} :stdin {:base64 "bnVsbA=="}}
                       (select-keys a [:cwd :env :stdin])))
            (expect (= {:handle {:id "second" :token "second"} :operation "cancel" :options {}}
                       (shell-reply! host "_operation" true)))
            (expect (= [431 432] (get-in (receive! host) [:value :value])))))))

  (it "sends inherited output to the eval and reports shell failures"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (eval! host 3 (pr-str '(try (babashka.process/shell ["test-command"])
                                    (catch clojure.lang.ExceptionInfo e (:exit (ex-data e))))))
          (shell-reply! host "" {:id "owned" :token "secret"
                                      :snapshot {:status "exited" :exit 19 :stdout "out" :stderr "err"}})
          (expect (= ["stdout" "out"] ((juxt :stream :text) (receive! host))))
          (expect (= ["stderr" "err"] ((juxt :stream :text) (receive! host))))
          (expect (= 19 (get-in (receive! host) [:value :value]))))))

  (it "refuses each API without the shell binding, even after reconfiguration"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (configure-shell! host 3 2 (rest shell-tools))
          (doseq [[id call] (map-indexed (fn [i call] [(+ 4 i) call])
                              ["babashka.process/process" "babashka.process/$" "babashka.process/sh"
                               "babashka.process/shell" "clojure.java.shell/sh"
                               "babashka.process/pb" "babashka.process/start" "babashka.process/exec"])]
            (send! host {:id id :op "eval" :revision 2 :source {:text (pr-str (list (symbol call) "test-command"))}})
            (let [reply (receive! host)]
              (expect (= "error" (get-in reply [:value :status])))
              (expect (= "shell_disabled" (get-in reply [:value :fault :code]))))))))

  (it "prints a shell task, a shell result and a Council list short"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 (conj shell-tools
                                           {:id "council.members" :path ["council" "members"] :is_built_in false
                                            :params []}))
          (let [verb shell-verb]
            (eval! host 3 (str "(def p (" verb " \"true\" {:wait 0})) (println p)"))
            (expect (= "true"
                       (:command (:options (shell-reply! host ""
                                                         {:id "owned" :token "secret"
                                                          :snapshot {:status "running" :pid 431}})))))
            (expect (= (str "running · pid 431 · true" (System/lineSeparator)) (:text (receive! host))))
            (expect (= "ok" (get-in (receive! host) [:value :status]))))
          (eval! host 4 "(println @p)")
          (shell-reply! host "_wait"
                        {:finished [{:snapshot {:status "exited" :exit 0 :stdout "ok" :stderr "warn"}}]})
          (expect (= (str "ok\n[stderr]\nwarn" (System/lineSeparator))
                     (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          ;; A finished handle prints as its result.
          (eval! host 5 "(println p)")
          (expect (= (str "ok\n[stderr]\nwarn" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (eval! host 6 "(def agents @(council/members)) (println agents)")
          (let [frame (receive! host)]
            (expect (= ["invoke" "council.members"] ((juxt :op :tool) frame)))
            (send! host {:id (:id frame)
                         :value [{"session_id" "abc" "title" "Build" "state" "running"}]}))
          (expect (= (str "abc · running · Build" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status]))))))

  (it "reads an attachment in chunks as bytes and prints an MCP answer short"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1
                            [{:id "read_attachment" :path ["read_attachment"] :is_built_in true
                              :params [{:name "target" :kind "positional_or_keyword" :required true}]}
                             {:id "docs.publish" :path ["docs" "publish"] :is_built_in false
                              :params [{:name "q" :kind "positional_or_keyword" :required true}]}])
          (eval! host 3 "(println (read-attachment \"wav\"))")
          (let [first-call (receive! host)
                cursor {:__vis_attachment_next__ (:id first-call)}]
            (expect (= {:target "wav"} (:args first-call)))
            (send! host {:id (:id first-call) :value (assoc cursor :data "YWJj")})
            (let [second-call (receive! host)]
              (expect (= {:target cursor} (:args second-call)))
              (send! host {:id (:id second-call) :value "ZA=="})))
          (expect (= (str "abcd" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (eval! host 4 "(println @(docs/publish \"x\"))")
          (let [frame (receive! host)]
            (send! host {:id (:id frame)
                         :value {"op" "mcp/call" "server" "docs" "tool" "publish"
                                 "content" [{"type" "text" "text" "found 2"}] "is_error" false}}))
          (expect (= (str "found 2" (System/lineSeparator)) (:text (receive! host))))
          (expect (= "ok" (get-in (receive! host) [:value :status]))))))

  (it "forwards list options and preserves the host page and reply shape"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (let [rows [{:id "t7" :status "running" :started_at "2026-01-01T00:00:00Z" :exit nil}]]
            (eval! host 3 (str "(" shell-verb "/list {:summary true :status :running :offset 10 :limit 5})"))
            (expect (= {:operation "list" :options {:summary true :status "running" :offset 10 :limit 5}}
                       (shell-reply! host "_operation" rows)))
            (expect (= rows (get-in (receive! host) [:value :value]))))
          (eval! host 4 (str "(" shell-verb "/list {:status :finished :offset 0 :limit 1})"))
          (expect (= {:operation "list" :options {:status "finished" :offset 0 :limit 1}}
                     (shell-reply! host "_operation" ["t1"])))
          (expect (= ["t1"] (get-in (receive! host) [:value :value])))
          (eval! host 5 (str "(" shell-verb "/list {:summary true})"))
          (shell-reply! host "_operation" ["t1"])
          (expect (= "invalid_shell" (get-in (receive! host) [:value :fault :code])))
          (eval! host 6 (str "(" shell-verb "/list {:offset -1})"))
          (expect (= {:operation "list" :options {:offset -1}}
                     (shell-reply! host "_operation" {:__vis_file_error__ {:kind "invalid_args"
                                                                              :message "Invalid offset."}})))
          (expect (= "invalid_args" (get-in (receive! host) [:value :fault :code]))))))

  (it "lists, opens and removes tasks by ID without a handle"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 shell-tools)
          (eval! host 3 (str "(" shell-verb "/list)"))
          (expect (= {:operation "list" :options {}} (shell-reply! host "_operation" ["t1" "t7"])))
          (expect (= ["t1" "t7"] (get-in (receive! host) [:value :value])))
          (eval! host 4 (str "(def t7 (" shell-verb "/get \"t7\")) (:pid t7)"))
          (expect (= {:operation "get" :options {:id "t7"}}
                     (shell-reply! host "_operation" {:id "t7" :token "owned" :snapshot {:status "running" :pid 431
                                                                                             :command "cargo test"}})))
          (expect (= 431 (get-in (receive! host) [:value :value])))
          (eval! host 5 (str "(" shell-verb "/output t7)"))
          (doseq [[options page] [[{:stream "stdout" :offset 0 :limit 262144} {:text "one\n" :next 4 :size 8}]
                                  [{:stream "stdout" :offset 4 :limit 262144} {:text "two\n" :next 8 :size 8}]
                                  [{:stream "stderr" :offset 0 :limit 262144} {:text "" :next 0 :size 0}]]]
            (expect (= {:handle {:id "t7" :token "owned"} :operation "read_text" :options options}
                       (shell-reply! host "_operation" page))))
          (expect (= {:stdout "one\ntwo\n" :stderr ""} (get-in (receive! host) [:value :value])))
          (eval! host 6 (str "(" shell-verb "/remove \"t1\")"))
          (expect (= {:operation "remove" :options {:id "t1"}} (shell-reply! host "_operation" false)))
          (expect (false? (get-in (receive! host) [:value :value])))
          ;; Get takes an ID, and output takes a job.
          (eval! host 7 (str "(" shell-verb "/get \"\")"))
          (expect (= "invalid_args" (get-in (receive! host) [:value :fault :code])))
          (eval! host 8 (str "(" shell-verb "/output \"t7\")"))
          (expect (= "invalid_args" (get-in (receive! host) [:value :fault :code])))))))

(defdescribe public-shell
  (it "returns pending jobs when input wakes an unbounded wait"
    (with-peer
      (fn [host]
        (hello! host)
        (configure-shell! host 2 1 shell-tools)
        (let [verb shell-verb
              handle {:id "t1" :token "owned"}]
          (eval! host 3 (str "(let [p (" verb " \"long\" {:wait 0}) "
                             "      {:keys [done pending]} (" verb "/wait [p] {:mode :all})] "
                             "  [(empty? done) (= [p] pending)])"))
          (shell-reply! host "" (assoc handle :snapshot {:status "running"}))
          (expect (= {:handles [handle] :timeout 600 :steerable true}
                     (shell-reply! host "_wait" {:done [] :pending [0] :finished [] :steered true})))
          (expect (= [true true] (get-in (receive! host) [:value :value])))))))

  (it "gives the whole output of a finished job and reads a cut text once"
    (with-peer
      (fn [host]
        (hello! host)
        (configure-shell! host 2 1 shell-tools)
        (eval! host 3 (str "(let [p (" shell-verb " \"loud\" {:wait nil})] [(count (:stdout @p)) (count (:stdout @p)) (:stderr @p)])"))
        (shell-reply! host "" {:id "t1" :token "owned"
                                    :snapshot {:status "exited" :exit 0 :stdout "a… cut …a" :stdout_omitted_chars 99
                                               :stderr "warn" :stderr_omitted_chars 0}})
        (expect (= "read_text" (:operation (shell-reply! host "_operation"
                                                         {:text (apply str (repeat 100 "a")) :next 100 :size 100}))))
        (expect (= [100 100 "warn"] (get-in (receive! host) [:value :value]))))))

  (it "binds the platform shell without a public session namespace"
    (with-peer
      (fn [host]
        (hello! host)
        (configure-shell! host 2 1 shell-tools)
        (let [verb shell-verb]
          (eval! host 3 (str "(do (assert (nil? (resolve 'session/shell))) (def p (" verb " \"long\")) (:stdout @p))"))
          (expect (= "long" (get-in (shell-reply! host "" {:id "t1" :token "owned" :snapshot {:status "running"}}) [:options :command])))
          (expect (= 10 (:timeout (shell-reply! host "_wait" {:done [] :pending [0] :finished []}))))
          (expect (= {:handles [{:id "t1" :token "owned"}] :timeout 600}
                     (shell-reply! host "_wait"
                                   {:done [0] :pending [] :finished [{:snapshot {:status "done" :exit 0 :stdout "hello"}}]})))
          (expect (= "hello" (get-in (receive! host) [:value :value]))))))))

(def fold-tool
  {:id "fold_session" :path ["fold_session"] :is_built_in true
   :params (mapv #(hash-map :name % :kind "positional_or_keyword" :required true)
                 ["key" "gist"])})

(defdescribe direct-fold
  (it "reports inner UTF-8 bytes for the active literal and preserves both siblings"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 [fold-tool])
          (doseq [[eval-id head tail] [[3 "" ""] [4 "(println " ")"]]]
            (let [prefix (str "(def s \"🏔\") ; (fold-session \"k\" \"Łódź\")\r\n"
                              head "(fold-session \"k\"\n \"")
                  gist "Łódź; 🎲"]
              (eval! host eval-id (str prefix gist "\")" tail " (inc 6)"))
              (let [{:keys [id args fold_span tool]} (receive! host)]
                (expect (= "fold_session" tool))
                (expect (= {:key "k" :gist gist} args))
                (expect (= {:start (wire/size prefix) :end (wire/size (str prefix gist))} fold_span))
                (send! host {:id id :value "ok"}))
              (when (seq head)
                (expect (= (str "ok" (System/lineSeparator)) (:text (receive! host)))))
              (expect (= 7 (get-in (receive! host) [:value :value]))))))))

  (it "keeps the span on the invoke frame for bulk arguments"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 [fold-tool])
          (let [prefix "(fold-session \"k\" \""
                gist (apply str (repeat 70000 "x"))
                raw (wire/utf8 (str prefix gist "\")"))]
            (send! host {:id 3 :op "eval" :revision 1
                         :source {:blob {:bytes (alength raw) :sha256 (digest raw)}}})
            (write-bulk! host 3 raw)
            (let [{:keys [id args_blob fold_span]} (receive! host)]
              (expect (some? args_blob))
              (expect (= {:start (count prefix) :end (+ (count prefix) (count gist))} fold_span))
              (expect (= gist (:gist (json/parse-string (wire/decode (read-bulk! host id)) true))))
              (send! host {:id id :value "ok"})
              (expect (= "ok" (get-in (receive! host) [:value :value]))))))))

  (it "leaves calls through helpers, expressions and rebound tools unattributed"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 [fold-tool])
          (doseq [[n source]
                  (map-indexed vector
                    ["(def s \"fact\") (fold-session \"k\" s)"
                     "(fold-session \"k\" (str \"fa\" \"ct\"))"
                     "(fold-session \"k\" \"fa\\u0063t\")"
                     "(fold-session \"k\" #_ \"fact\" \"fact\")"
                     "(fold-session \"k\" \"fact\" #_ \"fact\")"
                     "(fold-session \"k\" ; \"fact\"\n \"fact\")"
                     "(defn save [] (fold-session \"k\" \"fact\")) (save) ; (fold-session \"k\" \"fact\")"
                     "(let [s 1] (fold-session \"k\" \"fact\"))"
                     "(def alias fold-session) (alias \"k\" \"fact\")"
                     "(defn fold-session [k s] (alias k s)) (fold-session \"k\" \"fact\")"])]
            (eval! host (+ 3 n) source)
            (let [frame (receive! host)]
              (expect (= "fold_session" (:tool frame)))
              (expect (= {:key "k" :gist "fact"} (:args frame)))
              (expect (not (contains? frame :fold_span)))
              (send! host {:id (:id frame) :value "ok"})
              (expect (= "ok" (get-in (receive! host) [:value :value])))))))))

(defdescribe session-guidance
  (it "explains denied network calls without changing other errors"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(throw (java.net.SocketException. \"Operation not permitted\"))")
          (let [message (get-in (receive! host) [:value :fault :message])]
            (expect (str/includes? message "gateway"))
            (expect (str/includes? message "apropos")))
          (eval! host 4 "(throw (ex-info \"Permission denied\" {}))")
          (expect (= "Permission denied" (get-in (receive! host) [:value :fault :message]))))))
  (it "runs the fold reminder inside bb"
      (with-peer
        (fn [host]
          (hello! host)
          (configure-shell! host 2 1 [fold-tool])
          (let [descriptor (json/parse-string (slurp "vis-runtime.json") true)
                example (get-in descriptor [:session :presentation :fold_call])]
            (eval! host 3 (str/replace (second (str/split example #"`")) "{scope}" "\"t1\"")))
          (expect (= "t1" (:key (tool-reply! host "fold_session" "done"))))
          (expect (= "ok" (get-in (receive! host) [:value :status])))))))

(defdescribe session-paths
  (it "keeps ~ literal unless the block supplies the session home"
      (with-peer
        (fn [{:keys [home] :as host}]
          (hello! host)
          (configure! host)
          (eval! host 3 (str "(require '[clojure.java.io :as io] '[babashka.fs :as fs])\n"
                             "(.mkdir (io/file \"~\"))\n"
                             "(spit \"~/notes.txt\" \"literal\")\n"
                             "(let [f (io/file (System/getenv \"HOME\") \"notes.txt\")]\n"
                             "  (spit f \"home\")\n"
                             "  [(slurp \"~/notes.txt\") (slurp f) (str (io/file \"~\"))\n"
                             "   (System/getProperty \"user.home\") (str (fs/expand-home \"~\"))\n"
                             "   (= (str f) (str (fs/expand-home \"~/notes.txt\")))])"))
          (expect (= ["literal" "home" "~" home home true] (get-in (receive! host) [:value :value])))
          (expect (= "home" (slurp (fs/file home "notes.txt"))))
          (expect (= {:id 4 :value {}} (exchange! host {:id 4 :op "shutdown"}))))
        {:home true})))

(defdescribe restored-definitions
  (it "restores only an inert definition from a checkpoint"
      (let [probe (str (fs/path (fs/create-temp-dir {:prefix "vis-bb-forged-"}) "forged.txt"))
            row (fn [value] (str (json/generate-string value) "\n"))
            raw (.getBytes ^String (str (row {"name" "kept" "value" 7})
                                        (row {"name" nil "definition" (str "(spit " (pr-str probe) " \"bad\")")})
                                        (row {"name" "helper" "definition" "(defn helper [] :ok)"}))
                        StandardCharsets/UTF_8)]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (write-bulk! host 3 raw)
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 (str "[kept (helper) (.exists (clojure.java.io/file " (pr-str probe) "))]"))
            (expect (= [7 "ok" false] (get-in (receive! host) [:value :value])))))))

  (it "names the restored helper that failed, not another one on the same line"
      (let [row (fn [name source] (str (json/generate-string {"name" name "definition" source}) "\n"))
            raw (.getBytes ^String (str (row "one" "(defn one [x]\n  (nth x 1))") (row "two" "(defn two [x]\n  (nth x 2))"))
                           StandardCharsets/UTF_8)]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (write-bulk! host 3 raw)
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 "(two [])")
            (expect (= {:name "two" :text "(defn two [x]\n  (nth x 2))" :start_line 1 :line 2}
                       (get-in (receive! host) [:value :fault :outside]))))))))

(defdescribe argument-maps
  (it "keeps colliding aliases and rest names literal"
      (let [params [{"name" "a_b_c" "kind" "keyword_only" "required" false}
                    {"name" "my_args" "kind" "var_positional" "required" false}
                    {"name" "extra" "kind" "var_keyword" "required" false}]]
        (expect (= {"a-b_c" 1 "a_b-c" 2 "my-args" 3}
                   (#'tools/normalize params [{:a-b_c 1 :a_b-c 2 :my-args 3}] true)))))
  (it "aliases only unambiguous keyword names in open schemas"
      (let [params [{"name" "page_size" "kind" "positional_or_keyword" "required" true}
                    {"name" "extra" "kind" "var_keyword" "required" false}]
            optional (assoc-in params [0 "required"] false)
            both {"page_size" 1 "page-size" 2}]
        (expect (= {"page_size" 5} (#'tools/normalize params [{:page-size 5}] true)))
        (expect (= {"page_size" 5} (#'tools/normalize optional [{:page-size 5}] true)))
        (expect (= {"page-size" 5} (#'tools/normalize optional [{"page-size" 5}] true)))
        (doseq [args [[both] [{:page_size 1 :page-size 2}] [{"page_size" 1 :page-size 2}]
                      [{:page_size 1 "page-size" 2}] [1 {:page-size 2}]]]
          (expect (= both (#'tools/normalize params args true))))))
  (it "does not validate positional data as option names"
      (let [params [{"name" "word" "kind" "positional_or_keyword" "required" true}]]
        (doseq [data [{1 "x"} {"a-b" 1 "a_b" 2}]]
          (expect (= {"word" data} (#'tools/normalize params [data]))))))
  (it "keeps extra options when optional positional fields are absent"
      (let [params [{"name" "limit" "kind" "positional_or_keyword" "required" false}
                    {"name" "extra" "kind" "var_keyword" "required" false}]]
        (expect (= {"sort-by" "name"} (#'tools/normalize params [{:sort-by "name"}] true))))))
