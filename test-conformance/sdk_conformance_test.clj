(ns sdk-conformance-test
  (:require [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [vis]
            [vis.internal.context :as context]
            [vis.internal.wire :as wire]
            [vis.ui :as ui])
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
                         (str upstream ":contract/" file)))))

(defn- contract [file]
  (json/parse-string-strict (contract-text file)))

(def ^:private exchange-groups (delay (get (contract "fixtures/sdk-exchanges.json") "exchanges")))

(defn- cases []
  (for [[route exchanges] (sort-by key @exchange-groups)
        [i exchange] (map-indexed vector exchanges)
        :let [request (get exchange "request")
              [path query] (str/split (get request "path") #"\?" 2)]]
    (assoc exchange :case (str route " #" (inc (long i))) :route route
           "request" (cond-> (assoc request "path" path) query (assoc "query" query)))))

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

(defdescribe live-view-builders
  (it "builds the shared client logic declaration"
      (let [fixture (get (contract "fixtures/live-logic.json") "view")
            read-state (fn [path] {"$state" path})
            text (fn [& parts] {"$text" (vec parts)})
            button (fn [id label & [opts]] (ui/button id label (assoc opts :action "activate")))
            nodes [(button "toggle-done" "Show done"
                           {:on [{"$toggle" "/show_done"}]
                            :bind {:label {"$if" [(read-state "/show_done") "Hide done" "Show done"]}}
                            :hint "Done rows"})
                   (button "open-drawer" "Details" {:on [{"$set" ["/open" true]}]})
                   (button "sort-name" "Sort by name" {:is-local true :on [{"$sort" ["/order" "name"]}]})
                   (ui/tabs "tabs" {:state "/tab" :default "list"}
                            (ui/section "list" "List"
                                        (ui/paragraph "count" "-" {:bind {:text (text {"$count" (read-state "/rows")} " rows")}})
                                        (ui/each "rows" (read-state "/rows") "/id"
                                                 {:empty "No rows"
                                                  :sort {:state "/order" :keys {"name" {:path "/name"}}}}
                                                 (ui/paragraph "name" "-"
                                                               {:when {"$or" [(read-state "/show_done") {"$not" {"$item" "/done"}}]}
                                                                :bind {:text (text {"$index" true} ". " {"$item" "/name"})}})))
                            (ui/section "people" "People"
                                        (ui/avatar "ada" "Ada Lovelace" {:tone :ok})
                                        (ui/skeleton "loading" {:lines 2})))
                   (ui/dialog "drawer" "Details"
                              [(ui/paragraph "drawer-text" "Inside")
                               (button "close-drawer" "Close" {:on [{"$set" ["/open" false]}]})]
                              {:side :right :bind {:is-open (read-state "/open")}})
                   (ui/select "pick" [{:value "x" :label "X"} {:value "y" :label "Y"}]
                              {:label "Pick" :display :radio})]
            actual (apply ui/app "Live logic" {:state (get fixture "state")} nodes)
            expected (-> fixture
                         (assoc "placement" "attachment")
                         (assoc-in ["nodes" 3 "children" 1 "children" 1 "variant"] "text")
                         (update-in ["nodes" 5] dissoc "id"))]
        (expect (= expected (wire/value actual))))))

(defdescribe view-event-payloads
  (it "reads reorder and copy activation events without changing their fields"
      (let [exchange {:case "view events" :route "GET /v1/apps/:view-id/events"
                      "request" {"path" "/v1/apps/list/events" "query" "after=0" "headers" {}}
                      "response" {"status" 200 "headers" {"content-type" "application/json"}
                                  "body" {"json" {"events" [{"type" "reorder" "node_id" "rows"
                                                               "item_id" "a" "before_id" nil "seq" 1 "at" 10}
                                                              {"type" "activate" "node_id" "open"
                                                               "copy" {"each_id" "rows" "key" "a"}
                                                               "seq" 2 "at" 11}]
                                                   "cursor" 2}}}}]
        (direct! exchange)
        (bound! exchange))))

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

(defn- wire-bytes [value]
  (cond (bytes? value) {"__vis_bytes__" (.encodeToString (Base64/getEncoder) ^bytes value)}
        (map? value) (update-vals value wire-bytes)
        (vector? value) (mapv wire-bytes value)
        :else value))

(defdescribe guest-envelopes
  (it "decodes every contract envelope at any depth"
      (let [decode @(requiring-resolve 'session-tools/service-result)]
        (doseq [{:strs [name reply value printed error]} (get (contract "fixtures/guest-envelopes.json") "cases")]
          (if error
            (let [thrown (try (decode reply) nil (catch clojure.lang.ExceptionInfo e e))]
              (expect (= [(get error "kind") (get error "message")]
                         [(:code (ex-data thrown)) (ex-message thrown)]) name))
            (let [out (java.io.StringWriter.)
                  result (binding [*out* out] (decode reply))]
              (expect (= [value printed] [(wire-bytes result) (str out)]) name)))))))
