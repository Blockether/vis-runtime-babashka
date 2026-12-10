(ns extension-worker-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.io :as io]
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

(defn- with-peer
  [test!]
  ;; A short directory keeps the Unix socket path inside its length limit on macOS.
  ;; Windows has no /tmp, and its temporary directory path is short enough.
  (let [dir (fs/create-temp-dir (cond-> {:prefix "vis-bb-"} (not (fs/windows?)) (assoc :dir "/tmp")))
        path (str (fs/path dir "s"))
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
        package (str (fs/absolutize (or (System/getenv "VIS_BB_TEST_PACKAGE") "src")))
        argv [exe "--config" (str package "/bb.edn") "--classpath" package
              (str package "/extension_worker.clj") path]]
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
  (when (#{"hello" "stop"} (:op frame))
    (record! (str (:op frame) "_request") frame))
  (raw! host (str (json/generate-string frame) "\n")))

(defn- next-frame!
  [{:keys [^BufferedReader in]}]
  (when-let [line (awaited! (future (.readLine in)))]
    (let [{:keys [op error value] :as frame} (json/parse-string-strict line true)]
      (record! (cond op "host_call_request" error "error" :else "reply") frame)
      (when (and (map? value) (contains? value :protocol_version))
        (record! "hello_result" value))
      frame)))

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

(defdescribe extension-host-calls
  (it "routes concurrent extension service replies by ID"
      (with-peer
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
      (with-peer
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
