(ns vis.internal.http
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [vis.internal.context :as context]
            [vis.internal.wire :as wire])
  (:import [java.io InputStream]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(defn- headers [entries]
  (into {} (map (fn [[field value]] [(str/lower-case (name field)) value])) entries))

(defn client [url opts]
  (let [base (str/replace url #"/+$" "")
        defaults (headers (:headers opts))
        transport (or (:client opts) (http/client {:follow-redirects :never}))]
    {::context/request
     (fn [{:keys [method route query body content as] :as request}]
       (let [json? (contains? request :body)
             reply (http/request
                    (cond-> {:uri (str base route (when query (str "?" query)))
                             :method method :client transport :throw false :as (if (= as :stream) :stream :bytes)
                             :headers (merge (when json? {"content-type" "application/json"})
                                             defaults (:headers request))}
                      json? (assoc :body (json/generate-string (wire/value body)))
                      (some? content) (assoc :body content)))]
         {:status (:status reply) :headers (headers (:headers reply)) :content (:body reply)}))}))

(defn bound-request [{:keys [method content as] :as request}]
  (when (= as :stream)
    (throw (ex-info "The host request service does not stream." {:code "unsupported"})))
  (let [frame (cond-> (assoc (dissoc request :as) :method (name method))
                content (assoc :content (.encodeToString (Base64/getEncoder) ^bytes content)))
        {:strs [status headers content]} (context/call! :gateway-request frame)]
    {:status status :headers headers :content (.decode (Base64/getDecoder) ^String content)}))

(defn request! [client method route opts]
  (when-not (and (string? route) (str/starts-with? route "/")
                 (not (str/starts-with? route "//")) (not (re-find #"[?#]" route)))
    (throw (ex-info "Give a gateway path. Put the query in :query." {:vis/route route})))
  (when (and (contains? opts :body) (contains? opts :content))
    (throw (ex-info "Use :body or :content, not both." {})))
  ((or (::context/request client) bound-request)
   (cond-> (assoc opts :method (keyword (str/lower-case (name method))) :route route)
     (:headers opts) (update :headers headers))))

(defn- media-type [response]
  (some-> (get-in response [:headers "content-type"]) (str/split #";" 2) first str/trim str/lower-case))

(defn response-data [{:keys [content] :as response}]
  (when (instance? InputStream content)
    (throw (ex-info "Read a streaming response with events or close its input stream." {})))
  (let [type (media-type response)]
    (cond
      (and type (or (= "application/json" type) (str/ends-with? type "+json")))
      (json/parse-string-strict (String. ^bytes content StandardCharsets/UTF_8))
      (and type (str/starts-with? type "text/") (not= "text/event-stream" type))
      (String. ^bytes content StandardCharsets/UTF_8)
      :else content)))

(defn- event-frame [fields]
  (when (seq (:data fields))
    (cond-> {:event (get fields :event "message")
             :data (json/parse-string-strict (str/join "\n" (:data fields)))}
      (contains? fields :id) (assoc :id (:id fields)))))

(defn- read-frames [lines]
  (lazy-seq
   (loop [lines lines frame {}]
     (when-let [line (first lines)]
       (let [more (rest lines)]
         (if (empty? line)
           (if-let [event (event-frame frame)]
             (cons event (read-frames more))
             (recur more {}))
           (let [[field value] (str/split line #":" 2)
                 value (str/replace-first (or value "") #"^ " "")]
             (recur more (case field
                           "event" (assoc frame :event value)
                           "id" (assoc frame :id value)
                           "data" (update frame :data (fnil conj []) value)
                           frame)))))))))

(defn events [{:keys [content] :as response}]
  (when-not (= "text/event-stream" (media-type response))
    (throw (ex-info "The response is not an event stream." {:vis/status (:status response)})))
  (let [input (if (bytes? content) (java.io.ByteArrayInputStream. content) content)]
    (read-frames (line-seq (io/reader input :encoding "UTF-8")))))
