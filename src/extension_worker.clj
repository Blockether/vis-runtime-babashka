(ns extension-worker
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [extension-bindings :as bindings]
            [vis :as sdk]
            [vis.internal.context :as context]
            [vis.internal.wire :as wire])
  (:import [java.io ByteArrayInputStream]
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
  (let [lock (Object.)
        next-id (atom 0)
        level (atom :new)
        exports (atom nil)
        stopped (atom false)
        calls (atom {})
        pending (atom {})
        send! (fn [value]
                (let [text (json/generate-string (wire/value value))]
                  (when (> (count text) (* 48 1024 1024))
                    (throw (ex-info "Frame exceeds the limit." {})))
                  (locking lock
                    (.write out (str text "\n"))
                    (.flush out))))
        send-error! (fn [id e]
                      (send! {:id id :error {:code (or (:code (ex-data e))
                                                      (when (= :vis/unsupported (:type (ex-data e))) "unsupported")
                                                      "worker-error")
                                            :message (or (wire/error-text e) "The extension operation failed.")}}))
        cancelled {"code" "cancelled" "message" "The call was cancelled."}]
    (letfn [(host-call [call token service payload]
              (let [result (promise)]
                (locking lock
                  (when-not (= token (get-in @calls [call :token]))
                    (throw (ex-info (get cancelled "message") {:code "cancelled"})))
                  (when (>= (count @pending) 32)
                    (throw (ex-info "Too many host calls are waiting." {:code "pending_limit"})))
                  (let [id (swap! next-id inc)]
                    (send! {:id id :op "host_call" :call call :service (name service) :payload payload})
                    (swap! pending assoc id {:call call :result result})))
                (let [reply @result]
                  (cond
                    (contains? reply "error") (let [{:strs [message code]} (get reply "error")]
                                                (throw (ex-info message {:code code
                                                                         :type (when (= "unsupported" code)
                                                                                 :vis/unsupported)})))
                    (contains? reply "value") (get reply "value")
                    :else (throw (ex-info "Send a valid service reply." {:code "invalid_reply"}))))))
            (drop-call! [call]
              (when-let [{:keys [task]} (get @calls call)]
                (swap! calls dissoc call)
                (doseq [[id {:keys [result] owner :call}] @pending :when (= owner call)]
                  (swap! pending dissoc id)
                  (deliver result {"error" cancelled}))
                (when task (future-cancel task))))
            (start-call! [{:strs [id call target kind arguments context]}]
              (let [table (case kind "tool" :tools "callback" :callbacks nil)
                    handler (get-in @exports [table target])
                    token (Object.)
                    task (locking lock
                           (when-not (and (= :bound @level) handler)
                             (throw (ex-info "The target is not bound." {:code "undeclared-target"})))
                           (when (or (contains? @calls call) (>= (count @calls) 32))
                             (throw (ex-info "Too many extension calls or a duplicate call." {:code "pending_limit"})))
                           (swap! calls assoc call {:token token})
                           (try
                             (let [task (binding [context/*context* {::context/invoke (partial host-call call token)
                                                                     ::context/session-id (get-in context ["session" "id"])}
                                                  sdk/*setting-readers* (:setting-readers @exports)]
                                          (if (= "tool" kind)
                                            (apply-tool handler arguments)
                                            (handler arguments)))]
                               (when-not (future? task)
                                 (throw (ex-info "An async handler must return a future." {:code "sync_handler"})))
                               (swap! calls assoc-in [call :task] task)
                               task)
                             (catch Throwable e
                               (drop-call! call)
                               (throw e))))]
                (future
                  (try (let [value @task]
                         (locking lock
                           (when (= token (get-in @calls [call :token]))
                             (send! {:id id :value value}))))
                       (catch Throwable e
                         (locking lock
                           (when-not @stopped
                             (if (= token (get-in @calls [call :token]))
                               (send-error! id (or (ex-cause e) e))
                               (send-error! id (ex-info (get cancelled "message") {:code "cancelled"}))))))
                       (finally
                         (locking lock
                           (when (= token (get-in @calls [call :token]))
                             (drop-call! call))))))))
            (dispatch! [{:strs [id op role protocol_version package_dir declaration implementation prepared call] :as request}]
              (try
                (case op
                  "call" (start-call! request)
                  "cancel" (locking lock
                             (send! {:id id :value nil})
                             (drop-call! call))
                  (send! {:id id
                          :value (case op
                                   "hello" (do (when-not (and (= :new @level) (= "extension" role) (= 1 protocol_version))
                                                 (throw (ex-info "Expected an extension protocol version 1 handshake." {})))
                                               (reset! level :ready)
                                               {:protocol_version 1 :capabilities []})
                                   "bind" (do (when-not (= :ready @level) (throw (ex-info "The worker is not ready to bind." {})))
                                              (let [bound (bindings/bind! package_dir implementation declaration prepared)]
                                                (reset! exports bound)
                                                (reset! level :bound)
                                                (:reply bound)))
                                   "stop" (locking lock (reset! stopped true) nil)
                                   (throw (ex-info "Unknown extension operation." {:code "unsupported"})))}))
                (catch Throwable e (send-error! id e))))]
      (binding [*out* *err* *in* (java.io.StringReader. "")]
        (try
          (loop []
            (when-not @stopped
              (when-let [frame (read-frame in)]
                (if (contains? frame "op")
                  (dispatch! frame)
                  (locking lock
                    (let [id (get frame "id")]
                      (when-not (and (pos-int? id) (<= id @next-id))
                        (throw (ex-info "Unexpected service reply." {})))
                      (when-let [result (get-in @pending [id :result])]
                        (swap! pending dissoc id)
                        (deliver result frame)))))
                (recur))))
          (finally
            (locking lock
              (reset! stopped true)
              (doseq [call (keys @calls)] (drop-call! call)))))))))

(let [in (io/reader System/in :encoding "UTF-8")
      out (io/writer System/out :encoding "UTF-8")]
  (System/setIn (ByteArrayInputStream. (byte-array 0)))
  (System/setOut System/err)
  (serve! in out))
