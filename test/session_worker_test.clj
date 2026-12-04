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
                    (test! {:socket socket :in in :worker worker}))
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
  (when (#{"hello" "eval" "stop" "cancel"} (:op frame))
    (record! (str (:op frame) "_request") frame))
  (raw! host (str (json/generate-string frame) "\n")))

(defn- next-frame!
  [{:keys [^BufferedReader in]}]
  (when-let [line (awaited! (future (.readLine in)))]
    (let [{:keys [event error value] :as frame} (json/parse-string-strict line true)]
      (record! (cond event "output_event" error "error" :else "reply") frame)
      (when (map? value)
        (record! (if (contains? value :settled) "eval_result" "hello_result") value))
      frame)))

(defn- hello!
  ([host] (hello! host {}))
  ([host limits]
   (request! host {:id 1 :op "hello" :role "session" :protocol_version 1 :limits limits})
   (expect (= {:id 1 :value {:protocol_version 1 :capabilities []}} (next-frame! host)))))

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
