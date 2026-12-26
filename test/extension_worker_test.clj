(ns extension-worker-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [lazytest.core :refer [defdescribe expect it]])
  (:import [java.io BufferedReader OutputStream]
           [java.lang ProcessHandle]
           [java.nio.charset StandardCharsets]))

(defn- awaited!
  [task]
  (try (let [result (deref task 6000 ::timeout)]
         (when (= ::timeout result) (throw (ex-info "The fixture timed out." {})))
         result)
       (finally (future-cancel task))))

(defn- with-peer
  [test!]
  (let [dir (fs/create-temp-dir {:prefix "vis-bb-"})
        exe (-> (ProcessHandle/current) .info .command (.orElse nil) fs/absolutize str)
        package (str (fs/absolutize (or (System/getenv "VIS_BB_TEST_PACKAGE") "src")))
        argv [exe "--config" (str package "/bb.edn") "--classpath" package
              (str package "/extension_worker.clj")]]
    (try (let [worker (process/process argv {:dir (str dir) :err :string})]
           (try (with-open [in (io/reader (:out worker) :encoding "UTF-8") out (:in worker)]
                  (test! {:out out :in in :worker worker :dir dir}))
                (catch Throwable e
                  (when-let [exit (deref worker 50 nil)]
                    (binding [*out* *err*] (println (:err exit))))
                  (throw e))
                (finally (process/destroy-tree worker) @worker)))
         (finally (fs/delete-tree dir)))))

(defn- record!
  [definition frame]
  (when-let [path (System/getenv "VIS_SESSION_TEST_FRAMES")]
    (spit path (str (json/generate-string [definition frame]) "\n") :append true)))

(defn- send-bytes!
  [{:keys [^OutputStream out]} ^bytes raw]
  (.write out raw 0 (alength raw))
  (.flush out))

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
                "(ns fixture (:require [vis :as vis])) (vis/defasync probe [] (.println System/out \"not a frame\") [(vis/state-dir) (vis/session-id)])")
          (request! host {:id 1 :op "hello" :role "extension" :protocol_version 1 :limits {}})
          (expect (= 1 (:id (next-frame! host))))
          (request! host {:id 2 :op "bind" :package_dir (str dir) :implementation "fixture.clj#fixture"
                          :declaration {:tools [{:id "probe" :parameters []}]}})
          (expect (= {:id 2 :value {:bound ["probe"]}} (next-frame! host)))
          (doseq [[id call ctx] [[3 "first" {:session {:id "s1"}}] [4 "second" {}]]]
            (request! host {:id id :op "call" :call call :target "probe" :kind "tool" :arguments {} :context ctx}))
          (let [a (next-frame! host) b (next-frame! host)]
            (expect (= #{"first" "second"} (set (map :call [a b]))))
            (doseq [{:keys [id call]} [b a]] (host-reply! host {:id id :value call})))
          (expect (= #{{:id 3 :value ["first" "s1"]} {:id 4 :value ["second" nil]}}
                     (set [(next-frame! host) (next-frame! host)])))
          (stop! host 5))))

  (it "answers bind with only the names and the grants"
      ;; The host refuses a bind reply with any other field, and then no extension loads.
      (with-peer
        (fn [{:keys [dir] :as host}]
          (spit (fs/file dir "fixture.clj")
                (str "(ns fixture (:require [vis :as vis])) (def vis-prompt \"Old text\")"
                     " (vis/defasync prompt [_] \"Old text\") (vis/defasync context [_] \"Today\") (vis/defasync probe [] 1)"))
          (request! host {:id 1 :op "hello" :role "extension" :protocol_version 1 :limits {}})
          (next-frame! host)
          (request! host {:id 2 :op "bind" :package_dir (str dir) :implementation "fixture.clj#fixture"
                          :declaration {:tools [{:id "probe" :parameters []}] :context {:description "Today"}}})
          (expect (= {:id 2 :value {:bound ["context" "probe"]}} (next-frame! host)))
          (stop! host 3))))

  (it "names an error that has no text, and goes on after a failed assertion"
      (with-peer
        (fn [{:keys [dir] :as host}]
          (spit (fs/file dir "fixture.clj")
                (str "(ns fixture (:require [vis :as vis])) (vis/defasync empty-list [] (nth [] 1))"
                     " (vis/defasync zero [] (/ 1 0)) (defn direct {:vis/async true} [] (assert false))"))
          (request! host {:id 1 :op "hello" :role "extension" :protocol_version 1 :limits {}})
          (next-frame! host)
          (request! host {:id 2 :op "bind" :package_dir (str dir) :implementation "fixture.clj#fixture"
                          :declaration {:tools (mapv #(hash-map :id % :parameters []) ["empty-list" "zero" "direct"])}})
          (expect (nil? (:error (next-frame! host))))
          (doseq [[id target message] [[3 "empty-list" "IndexOutOfBoundsException"]
                                       [4 "direct" "AssertionError: Assert failed: false"]
                                       [5 "zero" "ArithmeticException: Divide by zero"]]]
            (request! host {:id id :op "call" :call target :target target :kind "tool" :arguments {}})
            (expect (= {:id id :error {:code "worker-error" :message message}} (next-frame! host))))
          (stop! host 6))))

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
