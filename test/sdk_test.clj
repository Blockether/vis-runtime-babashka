(ns sdk-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [lazytest.core :refer [defdescribe expect it]]
            [org.httpkit.server :as server]
            [vis]
            [vis.internal.context :as context])
  (:import [java.io InputStream]))

(defdescribe gateway-client
  (it "sends a request over HTTP and streams the event response"
      (let [seen (promise)
            listener (server/run-server
                      (fn [{:keys [body] :as request}]
                        (deliver seen (assoc (select-keys request [:request-method :uri :query-string])
                                             :body (slurp body :encoding "UTF-8")))
                        {:status 200 :headers {"content-type" "text/event-stream; charset=utf-8"}
                         :body (str ": keepalive\n\nid: 7\nevent: update\n"
                                    "data: {\"seq\":7,\n"
                                    "data: \"unknown\":true}\n\n")})
                      {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
        (try
          (let [client (vis/gateway (str "http://127.0.0.1:" (server/server-port listener)) {})
                reply (vis/gateway-request! client :post "/events" {:query "key=a%2Fb" :body {:test-key 7}
                                                                      :as :stream})]
            (expect (= 200 (:status reply)))
            (with-open [^InputStream stream (:content reply)]
              (expect (= [{:event "update" :id "7" :data {"seq" 7 "unknown" true}}]
                         (vec (vis/events (assoc reply :content stream)))))))
          (expect (= {:request-method :post :uri "/events" :query-string "key=a%2Fb"
                      :body "{\"test_key\":7}"}
                     (deref seen 1000 nil)))
          (finally (server/server-stop! listener))))))

(defn- record-calls
  "Run f with a host that records each call and answers with reply."
  [reply f]
  (let [calls (atom [])]
    (binding [context/*context*
              {::context/invoke (fn [service payload]
                                  (swap! calls conj [service payload])
                                  (reply service))}]
      (f))
    @calls))

(defdescribe seconds-on-the-wire
  (it "sends second-valued options as millisecond wire keys"
      (expect (= [[:bus-subscribe {:op :poll :id "s1" :wait-ms 2000}]
                  [:input-cancel {:op :poll :id "f1" :wait-ms 0}]
                  [:ask {:prompt "Go?" :timeout-ms 37}]]
                 (record-calls (constantly nil)
                               #(do (vis/bus-poll! "s1" 2)
                                    (vis/poll-input! "f1")
                                    (vis/ask! {:prompt "Go?" :timeout 0.037}))))))
  (it "refuses millisecond option names"
      (expect (= "Unknown option :timeout-ms. Use :timeout in seconds."
                 (try (record-calls (constantly nil) #(vis/ask! {:prompt "Go?" :timeout-ms 5}))
                      (catch clojure.lang.ExceptionInfo e (ex-message e))))))
  (it "reads the signal time from published_at"
      (expect (= {:topic "t" :scope :session :data 1 :published-at 1700000000000}
                 (let [seen (atom nil)]
                   (record-calls (constantly {"signal" {"topic" "t" "scope" "session" "data" 1
                                                        "published_at" 1700000000000}})
                                 #(reset! seen (vis/bus-poll! "s1" 0)))
                   @seen)))))

(defn- shell-calls
  "Run `f` with a host that answers the shell routes from `answers`. Returns the result and the calls."
  [answers f]
  (let [calls (atom [])
        result (binding [context/*context*
                         {::context/session-id "s1"
                          ::context/invoke
                          (fn [service {:keys [method route query body]}]
                            (let [call [method route (or query body)]
                                  [status value] (answers call [200 {"id" "t1" "status" "running"}])]
                              (swap! calls conj call)
                              {"status" status "headers" {"content-type" "application/json"}
                               "content" (.encodeToString (java.util.Base64/getEncoder)
                                                          (.getBytes ^String (json/generate-string value) "UTF-8"))}))}]
                 (f))]
    [result @calls]))

(defdescribe extension-shell
  ;; The host gives an extension no shell service. It runs shells through its session route.
  (it "starts a shell on the session route and reads the whole text of a cut stream"
      (let [ended {"id" "t1" "status" "exited" "exit" 0 "stdout" "a… cut …a" "stdout_omitted_chars" 9
                   "stderr" "warn" "stderr_omitted_chars" 0}
            [shell calls] (shell-calls {["get" "/v1/sessions/s1/shell/t1" "wait_ms=1000"] [200 ended]
                                        ["get" "/v1/sessions/s1/shell/t1/output" "stream=stdout&offset=0&limit=262144"]
                                        [200 {"text" "the whole text" "next" 14 "size" 14}]}
                                       #(vis/run-process! ["git" "log" "it's"] {:cwd "/w" :timeout 60}))]
        (expect (= ["the whole text" "warn" :exited 0] ((juxt :stdout :stderr :status :exit) shell)))
        (expect (= ["post" "/v1/sessions/s1/shell"
                    {:command (if (fs/windows?) "& 'git'" "'git'") :args ["log" "it's"]
                     :cwd "/w" :timeout 60}] (first calls)))
        (expect (= 3 (count calls)))))
  (it "sends input, stops, lists and finds a shell"
      (let [[_ calls] (shell-calls {} #(do (vis/shell-send! "t1" "y" {:is-enter true}) (vis/shell-cancel! "t1")))]
        (expect (= [["post" "/v1/sessions/s1/shell/t1/input" {:text "y" :is-enter true :is-last false}]
                    ["post" "/v1/sessions/s1/shell/t1/stop" {}]] calls)))
      (expect (= [:running] (first (shell-calls {["get" "/v1/sessions/s1/shell" nil] [200 {"shell" [{"id" "t1" "status" "running"}]}]}
                                                #(mapv :status (vis/shell-list))))))
      (expect (nil? (first (shell-calls {["get" "/v1/sessions/s1/shell/gone" "wait_ms=0"] [404 {"code" "shell-not-found"}]}
                                        #(vis/shell-attach "gone"))))))
  (it "reports a refused shell call"
      (expect (= ["No such directory." "bad-cwd"]
                 (first (shell-calls {["post" "/v1/sessions/s1/shell" {:cwd "/no" :command "ls"}]
                                      [400 {"code" "bad-cwd" "detail" "No such directory."}]}
                                     #(try (vis/shell! "ls" {:cwd "/no"})
                                           (catch clojure.lang.ExceptionInfo e [(ex-message e) (:code (ex-data e))]))))))))
