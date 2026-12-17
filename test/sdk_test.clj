(ns sdk-test
  (:require [lazytest.core :refer [defdescribe expect it]]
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
      (expect (= [[:shell ["ls" {:wait-ms 1500 :timeout-ms 60000 :cwd "/w"}]]
                  [:process [["ls"] {:timeout-ms 250}]]
                  [:bus-subscribe {:op :poll :id "s1" :wait-ms 2000}]
                  [:input-cancel {:op :poll :id "f1" :wait-ms 0}]
                  [:ask {:prompt "Go?" :timeout-ms 37}]]
                 (record-calls (constantly nil)
                               #(do (vis/shell! "ls" {:wait 1.5 :timeout 60 :cwd "/w"})
                                    (vis/run-process! ["ls"] {:timeout 0.25})
                                    (vis/bus-poll! "s1" 2)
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
