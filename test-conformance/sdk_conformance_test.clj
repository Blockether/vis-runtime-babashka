(ns sdk-conformance-test
  (:require [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [vis]
            [vis.internal.context :as context])
  (:import [java.io ByteArrayInputStream]
           [java.nio.charset StandardCharsets]
           [java.util Arrays Base64]))

(def ^:private upstream (str/trim (slurp "UPSTREAM")))

(defn- contract-text [file]
  (let [checkout (or (System/getenv "VIS_CHECKOUT") "../vis")]
    (when-not (re-matches #"[a-f0-9]{40}" upstream)
      (throw (ex-info "Pin a full Vis commit in UPSTREAM." {})))
    (:out (process/shell {:out :string}
                         "git" "-C" checkout "show"
                         (str upstream ":packages/vis-contract/resources/vis-contract/" file)))))

(defn- contract [file]
  (json/parse-string-strict (contract-text file)))

(def ^:private exchange-groups (delay (get (contract "fixtures/sdk-exchanges.json") "exchanges")))

(defn- cases []
  (for [[route exchanges] (sort-by key @exchange-groups)
        [i exchange] (map-indexed vector exchanges)]
    (assoc exchange :case (str route " #" (inc (long i))) :route route)))

(defn- from-base64 ^bytes [^String value]
  (.decode (Base64/getDecoder) value))

(defn- utf8 ^bytes [^String value]
  (.getBytes value StandardCharsets/UTF_8))

(defn- sse [events]
  (str/join (for [{:strs [event id data]} events]
              (str "event: " event "\n" (when (some? id) (str "id: " id "\n"))
                   "data: " (json/generate-string data) "\n\n"))))

(defn- body-bytes [body]
  (cond
    (contains? body "json") (utf8 (json/generate-string (get body "json")))
    (contains? body "text") (utf8 (get body "text"))
    (contains? body "base64") (from-base64 (get body "base64"))
    (contains? body "events") (utf8 (sse (get body "events")))
    :else (byte-array 0)))

(defn- extra-field [value]
  (cond
    (map? value) (assoc value "x_example_unknown" 1)
    (vector? value) (mapv extra-field value)
    :else value))

(defn- response-variants [response]
  (let [body (get response "body")]
    (cond
      (contains? body "json") [response (update-in response ["body" "json"] extra-field)]
      (contains? body "events") [response (update-in response ["body" "events"]
                                                     #(mapv (fn [e] (update e "data" extra-field)) %))]
      :else [response])))

(defn- check-response! [label {:strs [status headers body]} reply]
  (expect (= status (:status reply)) label)
  (expect (= headers (:headers reply)) label)
  (if-let [events (get body "events")]
    (with-open [^java.io.InputStream _ (:content reply)]
      (expect (= (mapv #(update-keys % keyword) events) (vec (vis/events reply))) label))
    (let [data (vis/response-data reply)]
      (cond
        (contains? body "json") (expect (= (get body "json") data) label)
        (contains? body "text") (expect (= (get body "text") data) label)
        :else (expect (Arrays/equals (body-bytes body) ^bytes data) label)))))

(defn- request-opts [{:strs [headers query body]}]
  (cond-> {}
    headers (assoc :headers headers)
    query (assoc :query query)
    (contains? body "json") (assoc :body (get body "json"))
    (contains? body "base64") (assoc :content (body-bytes body))
    (contains? body "text") (assoc :content (body-bytes body))))

(defn- direct! [{label :case :strs [request response] :keys [route]}]
  (let [{:strs [path query headers body]} request
        method (keyword (str/lower-case (first (str/split route #" " 2))))]
    (doseq [{status "status" reply-headers "headers" reply-body "body" :as recorded}
            (response-variants response)]
      (let [requests (atom 0)
            stream? (contains? reply-body "events")
            client (vis/gateway "http://127.0.0.1:7777"
                                {:client (fn [{:keys [uri] :as actual}]
                                           (swap! requests inc)
                                           (expect (= method (:method actual)) label)
                                           (expect (= path (.getRawPath uri)) label)
                                           (expect (= query (.getRawQuery uri)) label)
                                           (expect (= (merge (when (contains? body "json") {"content-type" "application/json"}) headers)
                                                      (:headers actual)) label)
                                           (expect (= (if stream? :stream :bytes) (:as actual)) label)
                                           (expect (false? (:throw actual)) label)
                                           (cond
                                             (contains? body "json")
                                             (expect (= (get body "json") (json/parse-string-strict (:body actual))) label)
                                             body (expect (Arrays/equals (body-bytes body) ^bytes (:body actual)) label)
                                             :else (expect (nil? (:body actual)) label))
                                           {:status status :headers reply-headers
                                            :body (if stream? (ByteArrayInputStream. (body-bytes reply-body)) (body-bytes reply-body))})})
            opts (cond-> (request-opts request) stream? (assoc :as :stream))]
        (check-response! label recorded (vis/gateway-request! client method path opts))
        (expect (= 1 @requests) label)))))

(defn- bound-routes []
  (into #{}
        (for [{:strs [path operations audience]} (get (contract "schema/gateway.json") "x-vis-routes")
              :when (= "sdk" audience)
              [method op] operations
              :when (and (get op "extension") (not= "sse" (get op "response")))]
          (str (str/upper-case method) " " path))))

(defn- bound! [{label :case :strs [request response] :keys [route]}]
  (let [{:strs [path query body]} request
        method (str/lower-case (first (str/split route #" " 2)))
        opts (update (request-opts request) :headers select-keys ["x-vis-client-id"])]
    (doseq [{status "status" headers "headers" reply-body "body" :as recorded} (response-variants response)]
      (let [calls (atom 0)]
        (binding [context/*context*
                  {::context/invoke
                   (fn [service {:keys [content] :as frame}]
                     (swap! calls inc)
                     (expect (= :gateway-request service) label)
                     (expect (= (assoc (dissoc opts :content) :method method :route path)
                                (dissoc frame :content)) label)
                     (expect (= query (:query frame)) label)
                     (when (and body (not (contains? body "json")))
                       (expect (Arrays/equals (body-bytes body) (from-base64 content)) label))
                     {"status" status "headers" headers
                      "content" (.encodeToString (Base64/getEncoder) (body-bytes reply-body))})}]
          (check-response! label recorded (vis/gateway-request! method path opts)))
        (expect (= 1 @calls) label)))))

(defdescribe sdk-contract
  (it "uses the pinned version and only published SDK route templates"
      (let [catalog (get (contract "schema/sdk.json") "x-vis-sdk")
            named (mapcat (fn [{:strs [route script_session_route related_routes]}]
                            (concat [route script_session_route] related_routes))
                          (get catalog "operations"))
            routes (into (disj (set named) nil) (get catalog "low_level_routes"))]
        (expect (= 1 (get (contract "fixtures/sdk-exchanges.json") "version")))
        (expect (seq (cases)))
        ;; Health is an operational probe, not a named SDK operation.
        (expect (every? (conj routes "GET /healthz") (keys @exchange-groups)))
        (expect (= (str/trim-newline (contract-text "schema/view.json"))
                   (str/trim-newline (slurp "src/vis/internal/view.json" :encoding "UTF-8"))))))

  (it "replays every exchange with the gateway client"
      (let [exchanges (cases)]
        (doseq [exchange exchanges] (direct! exchange))
        (println "Direct gateway exchanges:" (count exchanges))))

  (it "replays eligible non-stream exchanges with the extension host context"
      (let [routes (bound-routes)
            exchanges (filter (fn [{:keys [route] :strs [response]}]
                                (and (routes route) (not (contains? (get response "body") "events"))))
                              (cases))]
        (expect (seq exchanges))
        (doseq [exchange exchanges] (bound! exchange))
        (println "Host-bound gateway exchanges:" (count exchanges)))))
