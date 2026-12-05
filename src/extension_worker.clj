(ns extension-worker
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [extension-bindings :as bindings]
            [vis :as sdk]
            [vis.internal.context :as context]
            [vis.internal.wire :as wire])
  (:import [java.net UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.util Base64]))

(defn- read-frame
  [^java.io.Reader in]
  (let [buffer (StringBuilder.)]
    (loop []
      (let [ch (.read in)]
        (cond
          (= -1 ch) nil
          (= 10 ch) (json/parse-string (str buffer))
          (>= (.length buffer) (* 48 1024 1024)) (throw (ex-info "Frame exceeds the limit." {}))
          :else (do (.append buffer (char ch)) (recur)))))))

(defn- decode
  [value]
  (cond
    (and (map? value) (= #{"__vis_bytes__"} (set (keys value))))
    (.decode (Base64/getDecoder) ^String (get value "__vis_bytes__"))
    (map? value) (update-vals value decode)
    (vector? value) (mapv decode value)
    :else value))

(defn- apply-tool
  [[handler parameters] arguments]
  (let [required (filter #(get % "required") parameters)
        optional (remove #(get % "required") parameters)
        args (mapv #(decode (get arguments (get % "name"))) required)]
    (apply handler
           (cond-> args
             (seq optional)
             (conj (into {} (keep (fn [{:strs [name default] :as parameter}]
                                    (when (or (contains? arguments name) (contains? parameter "default"))
                                      [(keyword (str/replace name "_" "-"))
                                       (decode (get arguments name default))]))) optional))))))

(defn- serve!
  [in out]
  (let [next-id (atom 0)
        level (atom :new)
        exports (atom nil)
        stopped (atom false)
        cancelled (atom #{})
        owner (Thread/currentThread)
        send! (fn [value]
                (let [text (json/generate-string (wire/value value))]
                  (when (> (count text) (* 48 1024 1024))
                    (throw (ex-info "Frame exceeds the limit." {})))
                  (.write out (str text "\n"))
                  (.flush out)))]
    (letfn [(host-call [call service payload]
              (when-not (identical? owner (Thread/currentThread))
                (throw (ex-info "Call Vis services on the extension thread." {})))
              (let [id (swap! next-id inc)]
                (send! {:id id :op "host_call" :call call :service (name service) :payload payload})
                (loop []
                  (when (or @stopped (contains? @cancelled call))
                    (throw (ex-info "The call was cancelled." {:code "cancelled"})))
                  (if-let [reply (read-frame in)]
                    (cond
                      (contains? reply "op") (do (dispatch! reply) (recur))
                      (not= id (get reply "id")) (throw (ex-info "Unexpected service reply." {}))
                      (contains? reply "error") (let [{:strs [message code]} (get reply "error")]
                                                  (throw (ex-info message {:code code
                                                                           :type (when (= "unsupported" code)
                                                                                   :vis/unsupported)})))
                      (contains? reply "value") (get reply "value")
                      :else (throw (ex-info "Send a valid service reply." {:code "invalid_reply"})))
                    (throw (ex-info "Vis closed the extension connection." {}))))))
            (dispatch! [{:strs [id op role protocol_version package_dir declaration implementation
                                prepared call target kind arguments]}]
              (try
                (send! {:id id
                        :value
                        (case op
                          "hello" (do (when-not (and (= :new @level) (= "extension" role) (= 1 protocol_version))
                                        (throw (ex-info "Expected an extension protocol version 1 handshake." {})))
                                      (reset! level :ready)
                                      {:protocol_version 1 :capabilities []})
                          "bind" (do (when-not (= :ready @level) (throw (ex-info "The worker is not ready to bind." {})))
                                     (let [bound (bindings/bind! package_dir implementation declaration prepared)]
                                       (reset! exports bound)
                                       (reset! level :bound)
                                       (:reply bound)))
                          "call" (let [table (case kind "tool" :tools "callback" :callbacks nil)
                                       handler (get-in @exports [table target])]
                                   (when-not (and (= :bound @level) handler)
                                     (throw (ex-info "The target is not bound." {:code "undeclared-target"})))
                                   (try
                                     (binding [context/*context* {::context/invoke (partial host-call call)}
                                               sdk/*setting-readers* (:setting-readers @exports)]
                                       (if (= "tool" kind)
                                         (apply-tool handler arguments)
                                         (handler arguments)))
                                     (finally (swap! cancelled disj call))))
                          "cancel" (do (swap! cancelled conj call) nil)
                          "stop" (do (reset! stopped true) nil)
                          (throw (ex-info "Unknown extension operation." {:code "unsupported"})))})
                (catch Exception e
                  (send! {:id id :error {:code (or (:code (ex-data e))
                                                   (when (= :vis/unsupported (:type (ex-data e))) "unsupported")
                                                   "worker-error")
                                         :message (or (ex-message e) "The extension operation failed.")}}))))]
      (binding [*out* *err* *in* (java.io.StringReader. "")]
        (loop []
          (when-not @stopped
            (when-let [request (read-frame in)]
              (dispatch! request)
              (recur))))))))

(with-open [socket (SocketChannel/open (UnixDomainSocketAddress/of ^String (first *command-line-args*)))
            in (io/reader (Channels/newInputStream socket) :encoding "UTF-8")
            out (io/writer (Channels/newOutputStream socket) :encoding "UTF-8")]
  (serve! in out))
