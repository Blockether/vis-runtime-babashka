(ns session-peer-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]])
  (:import [java.io BufferedReader InputStream]
           [java.lang ProcessHandle]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(def limits
  {:frame_bytes 20971520 :depth 64 :source_inline_bytes 65536 :source_bytes 4194304
   :args_bytes 1048576 :tool_result_bytes 1048576 :pending_invokes 16 :invokes_per_eval 4096
   :metadata_bytes 65536 :display_bytes 65536 :state_bytes 268435456
   :output_bytes 8388608 :output_events 2048 :output_event_bytes 16384
   :pending_output_bytes 2097152 :inbound_work_bytes 33554432})

(def codec {:id "vis-babashka-data" :version 1})
(def token (apply str (repeat 64 "a")))

(defn- awaited! [task]
  (try (let [value (deref task 2500 ::timeout)]
         (when (= ::timeout value) (throw (ex-info "Peer timed out." {})))
         value)
       (finally (future-cancel task))))

(defn- with-peer [test!]
  (let [dir (fs/create-temp-dir (cond-> {:prefix "vis-bb-peer-"}
                                 (not (fs/windows?)) (assoc :dir "/tmp")))
        path (str (fs/path dir "s"))
        package (System/getenv "VIS_BB_TEST_PACKAGE")
        root (str (fs/absolutize (or package "src")))
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
        argv (if package
               (let [descriptor (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)]
                 (mapv #(-> % (str/replace "${bb}" exe) (str/replace "${runtime_dir}" root)
                            (str/replace "${control_socket}" path))
                       (get-in descriptor [:commands :session])))
               [exe "--config" (str root "/bb.edn") "--classpath" root (str root "/session_peer.clj") path])]
    (try (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
           (.bind server (UnixDomainSocketAddress/of path))
           (let [worker (process/process argv
                                         {:dir (str dir) :out :string :err :string})]
             (try (with-open [socket (awaited! (future (.accept server)))
                              in (io/reader (Channels/newInputStream socket) :encoding "UTF-8")]
                    (test! {:socket socket :in in :server server}))
                  (catch Throwable e
                    (when-let [exit (deref worker 50 nil)] (println (:err exit)))
                    (throw e))
                  (finally
                    (process/destroy-tree worker)
                    @worker))))
         (finally (fs/delete-tree dir)))))

(defn- send-raw! [^SocketChannel socket ^bytes raw]
  (let [buffer (ByteBuffer/wrap raw)]
    (while (.hasRemaining buffer) (.write socket buffer))))

(defn- record! [definition frame]
  (when-let [path (System/getenv "VIS_SESSION_TEST_FRAMES")]
    (spit path (str (json/generate-string [(str "runtime-session/" definition) frame]) "\n") :append true)))

(defn- send! [{:keys [socket]} frame]
  (record! (or (:op frame) (if (:error frame) "error_reply" "success_reply")) frame)
  (send-raw! socket (.getBytes (str (json/generate-string frame) "\n") StandardCharsets/UTF_8)))

(defn- receive! [{:keys [^BufferedReader in]}]
  (when-let [line (awaited! (future (.readLine in)))]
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
  (let [reply (exchange! host {:id 1 :op "hello" :role "session" :protocol_version 2
                               :limits (merge limits overrides) :features ["unknown"]})]
    (expect (= 2 (get-in reply [:value :protocol_version])))
    (expect (= codec (get-in reply [:value :codec])))
    (expect (= [] (get-in reply [:value :features])))))

(def echo-tool {:id "echo" :path ["demo" "echo"]
                :params [{:name "word" :kind "positional_or_keyword" :required true}]})

(defn- configure! [host]
  (expect (= {:id 2 :value {}}
             (exchange! host {:id 2 :op "configure" :revision 1
                              :context {"cwd" "/test"} :tools [echo-tool]}))))

(defn- eval! [host id source]
  (send! host {:id id :op "eval" :revision 1 :source {:text source}}))

(defn- digest [^bytes raw]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest (MessageDigest/getInstance "SHA-256") raw))))

(defn- bulk! [{:keys [^ServerSocketChannel server]} f]
  (awaited!
    (future
      (with-open [socket (.accept server)
                  in (Channels/newInputStream socket)]
        (expect (= (str token "\n") (String. (.readNBytes ^InputStream in 65) StandardCharsets/UTF_8)))
        (f socket in)))))

(defdescribe session-platform
  (it "advertises the Windows session role"
      (let [root (or (System/getenv "VIS_BB_TEST_PACKAGE") ".")
            descriptor (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)]
        (expect (some #{"session"} (:roles descriptor)))
        (expect (not-any? #{"session"} (get-in descriptor [:platforms :windows-x64 :unavailable]))))))

(defdescribe session-peer
  (it "does not count the joined eval thread as background work"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (doseq [id (range 3 35)]
            (eval! host id (str id))
            (expect (= ["ok" true id] ((juxt :status :reusable :value) (:value (receive! host)))))))))

  (it "delivers the shutdown reply before EOF even when the host reads later"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (send! host {:id 3 :op "shutdown"})
          (Thread/sleep 100)
          (expect (= {:id 3 :value {}} (receive! host)))
          (expect (nil? (receive! host))))))

  (it "installs tools, runs eager calls in parallel, and fences both output streams"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 (str "(def saved 7)\n(println \"hé\")\n"
                             "(binding [*out* *err*] (println \"warning\"))\n"
                             "(vis/gather (demo/echo \"a\") (demo/echo \"b\"))"))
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
          (eval! host 4 "[saved (get vis/session \"cwd\")]")
          (expect (= [7 "/test"] (get-in (receive! host) [:value :value])))
          (expect (= {:id 5 :value {}} (exchange! host {:id 5 :op "shutdown"})))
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

  (it "captures only tagged data and restores it in a fresh peer"
      (let [raw (with-peer
                  (fn [host]
                    (hello! host)
                    (configure! host)
                    (eval! host 3 "(def saved {:key #{1/3 3N}}) (defn not-data [] :omit) nil")
                    (expect (= "ok" (get-in (receive! host) [:value :status])))
                    (send! host {:id 4 :op "capture" :sink {:token token :max_bytes 4096}})
                    (let [raw (bulk! host (fn [_ ^InputStream in] (.readAllBytes in)))]
                      (expect (= ["not-data"] (mapv :name (get-in (receive! host) [:value :omissions]))))
                      raw)))]
        (with-peer
          (fn [host]
            (hello! host)
            (configure! host)
            (send! host {:id 3 :op "restore" :codec codec
                         :source {:token token :bytes (alength ^bytes raw) :sha256 (digest raw)}})
            (bulk! host (fn [^SocketChannel socket _] (send-raw! socket raw) (.shutdownOutput socket)))
            (expect (= {:id 3 :value {}} (receive! host)))
            (eval! host 4 "[(= saved {:key #{1/3 3N}}) (nil? (ns-resolve *ns* 'not-data))]")
            (expect (= [true true] (get-in (receive! host) [:value :value])))))))

  (it "fails gather promptly when a later call errors, and cancels its blocked sibling"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(vis/gather (demo/echo \"slow\") (demo/echo \"fails\"))")
          (let [{slow :id} (receive! host)
                {fails :id} (receive! host)]
            (send! host {:id fails :error {:code "tool_failed" :message "Failed."}})
            (let [{:keys [id call op]} (receive! host)]
              (expect (= ["invoke_cancel" slow] [op call]))
              (send! host {:id id :value "accepted"})
              (send! host {:id slow :error {:code "cancelled" :message "Cancelled."}}))
            (expect (= "tool_failed" (get-in (receive! host) [:value :fault :code])))))))

  (it "rejects a configure collision whole and fences stale stubs after a later configure"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (eval! host 3 "(def old demo/echo) nil")
          (expect (= "ok" (get-in (receive! host) [:value :status])))
          (let [configure {:id 4 :op "configure" :revision 2 :context {"cwd" "/new"}}
                collision (assoc echo-tool :id "x" :path ["vis" "session"])]
            (expect (= "binding_collision"
                       (get-in (exchange! host (assoc configure :tools [collision])) [:error :code])))
            (eval! host 5 "(get vis/session \"cwd\")")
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

  (it "verifies blob digest and exact EOF before eval or restore"
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (let [raw (.getBytes "(+ 4 5)" StandardCharsets/UTF_8)
                source {:token token :bytes (alength raw) :sha256 (digest raw)}
                write (fn [^SocketChannel socket _] (send-raw! socket raw) (.shutdownOutput socket))]
            (send! host {:id 3 :op "eval" :revision 1 :source {:blob source}})
            (bulk! host write)
            (expect (= 9 (get-in (receive! host) [:value :value]))))))
      (with-peer
        (fn [host]
          (hello! host)
          (configure! host)
          (send! host {:id 3 :op "restore" :codec codec :source {:token token :bytes 3 :sha256 (digest (byte-array 3))}})
          (bulk! host (fn [^SocketChannel socket _] (send-raw! socket (byte-array 4)) (.shutdownOutput socket)))
          (expect (= "invalid_blob" (get-in (receive! host) [:error :code])))
          (expect (nil? (receive! host))))))

  (it "rejects duplicate JSON keys before dispatch"
      (with-peer
        (fn [host]
          (hello! host)
          (send-raw! (:socket host) (.getBytes "{\"id\":2,\"id\":3,\"op\":\"shutdown\"}\n" StandardCharsets/UTF_8))
          (expect (nil? (receive! host)))))))
