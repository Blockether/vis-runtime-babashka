(ns sdk-test
  (:require [lazytest.core :refer [defdescribe expect it]]
            [org.httpkit.server :as server]
            [vis])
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
                reply (vis/gateway-request! client :post "/v1/events" {:query "key=a%2Fb" :body {:test-key 7}
                                                                      :as :stream})]
            (expect (= 200 (:status reply)))
            (with-open [^InputStream stream (:content reply)]
              (expect (= [{:event "update" :id "7" :data {"seq" 7 "unknown" true}}]
                         (vec (vis/events (assoc reply :content stream)))))))
          (expect (= {:request-method :post :uri "/v1/events" :query-string "key=a%2Fb"
                      :body "{\"test_key\":7}"}
                     (deref seen 1000 nil)))
          (finally (server/server-stop! listener))))))
