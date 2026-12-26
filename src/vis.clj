(ns vis
  "The Vis SDK. Use an explicit gateway client or the host context of the current call."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [vis.internal.context :as context]
            [vis.internal.http :as http]
            [vis.internal.shell-text :as shell-text]
            [vis.ui]
            [vis.ui.app]
            [vis.ui.canvas]
            [vis.ui.diff]
            [vis.ui.limit]
            [vis.ui.picture]
            [vis.ui.scene]
            [vis.ui.select]
            [vis.ui.table]
            [vis.ui.toggle])
  (:import [java.nio.file CopyOption Files LinkOption OpenOption StandardCopyOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.util Base64]))

(def ^:dynamic ^:no-doc *invoke* nil)

(def ^:dynamic ^:no-doc *definitions* nil)

(defn session-id
  "The session ID for this extension call, or nil for a sessionless call."
  []
  (::context/session-id context/*context*))

(def ^:dynamic session nil)

(def ^:dynamic roots {})

(def ^:private registry (atom {}))

(declare ^:private bind-tool! unbind-tool! send-request)

(defrecord Page [text next-offset is-capped]
  Object
    (toString [_] text))

(defmethod print-method Page [page out] (.write ^java.io.Writer out ^String (:text page)))

(defn- page
  [text offset resume window walk]
  (with-meta (->Page text offset (some? resume)) {::resume resume ::window window ::walk walk}))

(defn- encode
  [value]
  (cond (bytes? value) {"__vis_bytes__" (.encodeToString (Base64/getEncoder) ^bytes value)}
        (map? value) (into {}
                           (map (fn [[k v]]
                                  [(if (keyword? k) (name k) k) (encode v)]))
                           value)
        (coll? value) (mapv encode value)
        (or (symbol? value) (keyword? value)) (str (if (keyword? value) (name value) value))
        :else value))

(defn- page-request
  [request]
  {"tool" "__vis_page_call__" "args" [request] "kwargs" nil})

(defn- decode-bytes ^bytes [^String data]
  (.decode (Base64/getDecoder) data))

(defn- decode
  [value]
  (cond (vector? value) (mapv decode value)
        (not (map? value)) value
        (contains? value "__vis_bytes__") (decode-bytes (get value "__vis_bytes__"))
        (contains? value "__vis_display__")
        (let [result (decode (get value "value"))]
          (if (map? result) (vary-meta result assoc :vis/display (get value "__vis_display__")) result))
        (contains? value "__vis_file_error__")
        (let [{:strs [kind message]} (get value "__vis_file_error__")]
          (throw (ex-info message {:file/error-type kind})))
        (contains? value "__vis_page__")
        (let [{:strs [text next_offset next all data]}
              (get value "__vis_page__")

              resume
              (when next (fn [] (send-request (page-request next))))

              window
              (when all (fn [count-arg] (send-request (page-request (merge all count-arg)))))

              walk
              (when all (fn [n] (send-request (page-request (assoc all "door" "page_pages" "max_pages" (encode n))))))]

          (into (page text next_offset resume window walk) (update-vals (or data {}) decode)))
        (contains? value "__vis_print__") (do (when-some [text (get value "__vis_print__")]
                                                (print (str text "\n")) (flush))
                                              (decode (get value "value")))
        (contains? value "__vis_bind__") (let [{:strs [tools remove]} (get value "__vis_bind__")]
                                           (doseq [id remove]
                                             (unbind-tool! id))
                                           (doseq [row tools]
                                             (bind-tool! row))
                                           (decode (get value "value")))
        :else (update-vals value decode)))

(defn- send-request
  [{:strs [tool args kwargs]}]
  (when-not *invoke* (throw (ex-info "No Vis block is active." {})))
  (decode (*invoke* tool args kwargs)))

(defn- rpc [tool args kwargs]
  (send-request {"tool" tool "args" (mapv encode args) "kwargs" (when kwargs (encode kwargs))}))

(defn ^:no-doc call [tool & args] (rpc tool args nil))

(defn ^:no-doc unbind-tool!
  [id]
  (locking registry
    (when-let [{:keys [qualified interned?]} (get @registry id)]
      (when interned? (ns-unmap (symbol (namespace qualified)) (symbol (name qualified))))
      (swap! registry dissoc id))))

(defn ^:no-doc bind-tool!
  [{:strs [id name doc contract local prefix keywords keyword_result keyword_items symbol_items]}]
  (locking registry
    (unbind-tool! id)
    (when name
      (let [qualified
            (symbol name)

            space
            (symbol (namespace qualified))

            member
            (symbol (clojure.core/name qualified))

            ns
            (or (find-ns space) (create-ns space))

            existing
            (get (ns-interns ns) member)

            interned?
            (and (not local) (not existing))

            v
            (if interned?
              (intern ns
                      member
                      (fn [& args]
                        (let [args
                              (vec args)

                              tail
                              (peek args)

                              kwargs?
                              (and keywords (map? tail) (seq tail) (every? keyword? (keys tail)))

                              result
                              (rpc (or (first prefix) id)
                                   (into (vec (rest prefix)) (if kwargs? (pop args) args))
                                   (when kwargs? tail))]

                          (cond keyword_result (update-keys result keyword)
                                keyword_items (mapv #(update-keys % keyword) result)
                                symbol_items (mapv symbol result)
                                :else result))))
              existing)]

        (when (or local interned?)
          (when-not v (throw (ex-info (str "Missing local guest binding: " name) {})))
          (alter-meta! v assoc :doc doc :contract contract)
          (swap! registry assoc id {:qualified qualified :interned? interned?}))))))

(defn wait-first
  [handles & [millis]]
  (let [result (rpc "wait_first" [handles millis] nil)]
    {:done (mapv handles (get result "done"))
     :pending (mapv handles (get result "pending"))}))

(defn defs
  ([] (defs nil))
  ([target] (when *definitions* (*definitions* target))))

(defn next-page
  [page]
  (when-let [resume (::resume (meta page))]
    (resume)))

(defn pages
  ([first-page] (pages first-page nil))
  ([first-page max-pages]
   (let [walk (or (::walk (meta first-page))
                  (throw (ex-info "The host did not supply a walk for this page." {})))
         rest-pages (walk max-pages)]
     (if (= 0 max-pages) [] (into [first-page] rest-pages)))))

(defn- page-window [page count-arg]
  (if-let [window (::window (meta page))]
    (window count-arg)
    (throw (ex-info "The host did not supply a window for this page." {}))))

(defn all
  ([page] (page-window page nil))
  ([page max-pages] (page-window page {"max_pages" (encode max-pages)})))

(defn gather
  "Deref calls already in flight and return their values in order."
  [& calls]
  (let [results (mapv #(try {:value @%} (catch Exception e {:error e})) calls)]
    (when-let [error (some :error results)] (throw error))
    (mapv :value results)))

(defmacro defasync
  "Define an extension handler that starts on a future and returns it."
  [name & decls]
  (let [[doc decls] (if (string? (first decls)) [(first decls) (next decls)] [nil decls])
        [args & body] decls]
    `(defn ~(vary-meta name assoc :vis/async true) ~@(when doc [doc]) ~args (future ~@body))))

(defmacro defasync-
  "Define a private async extension handler."
  [name & decls]
  `(defasync ~(vary-meta name assoc :private true) ~@decls))

(def ^:dynamic ^:no-doc *setting-readers* {})
(def ^:dynamic ^:no-doc *settings-reading* #{})

(defn setting
  "Read a setting declared by this extension."
  [id]
  (let [id (name id)
        reader (get *setting-readers* id)]
    (if (and reader (not (contains? *settings-reading* id)))
      (let [root (context/call! :setting-root nil)
            value (binding [*settings-reading* (conj *settings-reading* id)]
                    @(reader {"root" root}))]
        (context/call! :setting {"id" id "default" value}))
      (context/call! :setting id))))

(defn live!
  "Open or control a view. Give an app action ID in :on-event when opening it."
  [envelope]
  (context/call! :live (cond-> envelope
                 (keyword? (:on-event envelope)) (update :on-event #(str/replace (name %) "-" "_")))))

(defn auth-print!
  "Show one instruction during a provider sign-in callback."
  [line]
  (context/call! :provider-auth-print (str line)))

(defn getenv
  "Read an environment variable that permissions.env declares, or nil if it has no value.
   Vis takes it from its configuration, the project's .env files or the gateway's environment."
  [name]
  (context/call! :env name))

(defn host-env
  "Read a declared name from the host process, not from the session root."
  [name]
  (context/call! :host-env name))

(defn hook-env
  "Return the per-call environment delta and the session scratch variables."
  []
  (context/call! :hook-env nil))

(defn state-dir
  "Return the absolute path to this extension's state directory."
  []
  (context/call! :state-dir nil))

(defn attach-file!
  "Attach a file to this tool call. Give an absolute path."
  ([path] (attach-file! path {}))
  ([path opts] (context/call! :attach (assoc opts :path (str path)))))

(defn attach-bytes!
  "Attach bytes to this tool call. Give :filename or :media-type in opts."
  [^bytes data opts]
  (context/call! :attach (assoc opts :base64 (.encodeToString (Base64/getEncoder) data))))

(defn caller
  "Return the session ID, turn number, and whether the caller is a child session."
  []
  (let [row (context/call! :caller nil)]
    {:session-id (get row "session_id") :turn (get row "turn") :is-child (get row "is_child")}))

(defn session-root
  "Return the absolute root path of the calling session."
  []
  (context/call! :session-root nil))

(defn temp-dir "Return a writable scratch directory for this tool call." [] (context/call! :temp-dir nil))

(defn- millis
  "Convert seconds to whole milliseconds, or keep nil."
  [seconds]
  (when (some? seconds)
    (when-not (and (number? seconds) (not (neg? seconds)))
      (throw (ex-info "Give the time in seconds as a number of 0 or more." {:code "invalid" :value seconds})))
    (long (Math/round (* 1000.0 (double seconds))))))

(defn- seconds-opts
  "Replace second-valued options with their millisecond wire keys."
  [opts renames]
  (when-let [old (some #{:timeout-ms :wait-ms :timeout-secs} (keys opts))]
    (throw (ex-info (str "Unknown option " old ". Use :timeout in seconds.") {:code "invalid"})))
  (reduce-kv (fn [opts k wire]
               (if (contains? opts k)
                 (-> opts (dissoc k) (assoc wire (millis (get opts k))))
                 opts))
             opts
             renames))

(defn ask!
  "Ask for text or confirmation. Set :is-masked for a secret or :is-confirmation for Continue/Stop.
   :timeout limits the wait in seconds."
  [opts]
  (let [row (context/call! :ask (seconds-opts opts {:timeout :timeout-ms}))]
    {:status (keyword (get row "status")) :value (get row "value")}))

(defn- shell-call!
  "Call one shell route of the session. The gateway runs the shells of extensions."
  [method tail opts]
  (let [response (http/request! context/*context* method (str "/v1/sessions/" (session-id) "/shell" tail) opts)
        value (http/response-data response)]
    (when (<= 400 (:status response))
      (throw (ex-info (or (get value "detail") (get value "title") "The shell call failed.")
                      {:code (get value "code") :status (:status response)})))
    value))

(defn shell-output
  "Read the whole text of :stdout or :stderr of a shell, also while it runs."
  ([id] (shell-output id :stdout))
  ([id stream]
   (shell-text/whole (fn [{:keys [stream offset limit]}]
                       (shell-call! :get (str "/" id "/output")
                                    {:query (str "stream=" stream "&offset=" offset "&limit=" limit)}))
                     (name stream))))

(defn- shell-stream
  "The text of a stream after the shell ends. Read the whole text if the host cut it."
  [row stream]
  (if (pos? (get row (str stream "_omitted_chars") 0))
    (shell-output (get row "id") stream)
    (get row stream)))

(defn- shell-handle
  [row]
  {:id (get row "id")
   :exit (get row "exit")
   :stdout (shell-stream row "stdout")
   :stderr (shell-stream row "stderr")
   :status (keyword (get row "status"))
   :command (get row "command")
   :cwd (get row "cwd")
   :pid (get row "pid")})

(defn shell-wait
  "Wait up to timeout seconds for a shell to end. Use 0 to read its state now, and nil to wait without a limit."
  [id timeout]
  (let [deadline (some-> (millis timeout) (* 1000000) (+ (System/nanoTime)))]
    (loop []
      (let [left (if deadline (quot (- deadline (System/nanoTime)) 1000000) 1000)
            row (shell-call! :get (str "/" id) {:query (str "wait_ms=" (max 0 (min 1000 left)))})]
        (if (and (= "running" (get row "status")) (pos? left))
          (recur)
          (shell-handle row))))))

(defn shell!
  "Start a shell command in the session. :wait gives it that many seconds to end first.
   :timeout stops it after that many seconds. Also takes :id, :args, :cwd, :env, :stdin, :is-tty,
   :is-stdin-open, :is-jailed and :allow-read-write."
  ([command] (shell! command {}))
  ([command opts]
   (let [opts (seconds-opts opts {})
         row (shell-call! :post "" {:body (assoc (dissoc opts :wait) :command command)})]
     (if (:wait opts)
       (shell-wait (get row "id") (:wait opts))
       (shell-handle row)))))

(defn run-process!
  "Run an argument vector and wait for it to end. Takes the options of shell!.
   :timeout stops the process after that many seconds."
  ([argv] (run-process! argv {}))
  ([[program & args] opts]
   (let [windows? (str/starts-with? (System/getProperty "os.name") "Windows")
         command (if windows?
                   (str "& '" (str/replace program "'" "''") "'")
                   (str "'" (str/replace program "'" "'\"'\"'") "'"))]
     (shell-wait (:id (shell! command (assoc opts :args (vec args)))) nil))))

(defn shell-attach
  "Return the shell with this ID or start name, or nil if there is none."
  [id]
  (try (shell-wait id 0)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= 404 (:status (ex-data e))) (throw e)))))

(defn shell-list
  "List the shells of this extension in the session."
  []
  (mapv shell-handle (get (shell-call! :get "" nil) "shell")))

(defn shell-send!
  "Send text to the input of a shell. Start the shell with :is-tty true or :is-stdin-open true.
   :is-enter true adds a newline, and :is-last true closes the input after the text."
  ([id text] (shell-send! id text {}))
  ([id text {:keys [is-enter is-last]}]
   (shell-call! :post (str "/" id "/input") {:body {:text text :is-enter (boolean is-enter) :is-last (boolean is-last)}})
   nil))

(defn shell-cancel!
  "Stop a shell and its child processes."
  [id]
  (shell-call! :post (str "/" id "/stop") {:body {}})
  nil)

(defn- speech-value
  [value]
  (cond (map? value) (into {}
                           (map (fn [[k v]]
                                  [(keyword (str/replace k "_" "-")) (speech-value v)]))
                           value)
        (vector? value) (mapv speech-value value)
        :else value))

(defn speech!
  "Call :voices, :speak, :transcribe, :add-voice, :update-voice, or :remove-voice.
   Audio enters and leaves as :base64 strings."
  [op payload]
  (speech-value (context/call! :speech [(name op) payload])))

(defn publish-activity!
  "Replace the presentation on the current Activity row. Returns false outside an observed call."
  [presentation]
  (context/call! :activity-publish presentation))

(defn calling-provider
  "Return the provider that made this tool call, or nil if no model called it."
  []
  (context/call! :context-provider nil))

(defn detached?
  "Return true when the current Task is detached from its caller."
  []
  (context/call! :context-detached nil))

(defn bus-publish!
  "Publish JSON data on a topic in :session or :global scope. Return the number of subscribers."
  ([topic data] (bus-publish! topic data :session))
  ([topic data scope]
   (get (context/call! :bus-publish {:topic topic :data data :scope scope}) "delivered")))

(defn bus-subscribe!
  "Open a pollable stream for a topic pattern. Scope defaults to :session; use :global or nil for both."
  ([pattern] (bus-subscribe! pattern :session))
  ([pattern scope]
   (get (context/call! :bus-subscribe
               (cond-> {:op :open :pattern pattern}
                 scope
                 (assoc :scope scope)))
        "id")))

(defn bus-poll!
  "Read the next signal from a subscription. Wait at most timeout seconds, or return nil."
  ([id] (bus-poll! id 0))
  ([id timeout]
   (when-let [signal (get (context/call! :bus-subscribe {:op :poll :id id :wait-ms (millis timeout)}) "signal")]
     {:topic (get signal "topic")
      :scope (keyword (get signal "scope"))
      :data (get signal "data")
      :published-at (get signal "published_at")})))

(defn bus-close!
  "Close a subscription that this worker opened in this session."
  [id]
  (get (context/call! :bus-subscribe {:op :close :id id}) "is_closed"))

(defn gateway
  "Make a client for a running Vis gateway. Supply its URL and HTTP :headers.
   This function does not start the gateway or look up credentials."
  [url opts]
  (http/client url opts))

(defn gateway-request!
  "Send a request with the bound host context or an explicit gateway client.
   Use :query for encoded query text, :body for JSON or :content for bytes.
   A direct client also accepts :headers and :as :stream. Close the stream after use.
   Returns :status, :headers and :content, also for HTTP errors."
  ([method route] (gateway-request! method route nil))
  ([method route opts] (gateway-request! context/*context* method route opts))
  ([client method route opts] (http/request! client method route opts)))

(defn response-data
  "Return JSON data, text, or bytes based on the content type. JSON object keys stay strings.
  View event data stays as sent, including copy on activate and before_id on reorder.
  A null before_id means move the item to the end."
  [response]
  (http/response-data response))

(defn events
  "Read JSON events lazily from a gateway response. Consume the events before closing its stream."
  [response]
  (http/events response))

(defn list-models!
  "Read the gateway model catalog. Filter by :provider or :is-available."
  ([] (list-models! {}))
  ([opts] (speech-value (context/call! :model-list opts))))

(defn- job-events
  [poll previous]
  (lazy-seq (let [job (loop []

                        (let [snapshot (speech-value (poll))]
                          (if (= snapshot previous) (do (Thread/sleep 150) (recur)) snapshot)))]
              (cons job (when-not (:is-done job) (job-events poll job))))))

(defn speech-events
  "Return a lazy sequence of changed synthesis job snapshots through completion.
   Read the sequence on the tool thread; it uses the job's current state, not a replay log."
  [job-id]
  (job-events #(context/call! :speech-events {:job-id job-id}) nil))

(defn transcription-events
  "Return a lazy sequence of changed transcription job snapshots through completion."
  [job-id]
  (job-events #(context/call! :speech-transcription-events {:job-id job-id}) nil))

(defn speech-model!
  "Read the state of a speech model. Set :prepare true to start preparing the model."
  ([] (speech-model! {}))
  ([opts] (speech-value (context/call! :speech-model opts))))

(defn voice-sample!
  "Read the audio sample for a voice. Give an optional engine ID. Returns bytes."
  ([voice-id] (voice-sample! voice-id nil))
  ([voice-id engine]
   (let [row (context/call! :voice-sample
                    (cond-> {:voice-id voice-id}
                      engine
                      (assoc :engine engine)))]
     (.decode (Base64/getDecoder) ^String (get row "base64")))))

(defn notify!
  "Send a session notice. Options include :level, :title, and :duration-ms."
  ([text] (notify! text {}))
  ([text opts] (context/call! :notify (assoc opts :text text))))

(defn vc-files
  "List absolute paths under the session root that Git tracks or does not ignore."
  []
  (context/call! :vc-files nil))

(defn project-root
  "Return the absolute path to the extension's project in the calling session."
  []
  (context/call! :project-root nil))

(defn state-get
  "Read a value from the extension's persistent store, or return default."
  ([key] (state-get key nil))
  ([key default]
   (let [value (context/call! :state-get {:key (name key)})]
     (if (nil? value) default value))))

(defn state-set!
  "Set a JSON value in the extension's persistent store."
  [key value]
  (context/call! :state-set {:key (name key) :value value}))

(defn state-delete!
  "Remove a key from the extension's persistent store."
  [key]
  (context/call! :state-delete {:key (name key)}))

(defn state-pop!
  "Remove a key and return its value, or return default if the key is absent."
  ([key] (state-pop! key nil))
  ([key default]
   (let [value (context/call! :state-pop {:key (name key)})]
     (if (nil? value) default value))))

(defn state-keys "List the keys in the extension's persistent store." [] (context/call! :state-keys nil))

(defn state-items
  "List key and value pairs in the extension's persistent store."
  []
  (context/call! :state-items nil))

(defn state-clear!
  "Remove all values from the extension's persistent store."
  []
  (context/call! :state-clear nil))

(defn state-update!
  "Store the given key and value pairs in the extension's persistent store."
  [values]
  (context/call! :state-update
         {:values (into {}
                        (map (fn [[k v]]
                               [(name k) v]))
                        values)}))

(defn- input-answer
  [row]
  (when row
    {:is-submitted (get row "is_submitted")
     :reason (keyword (get row "reason"))
     :request-id (get row "request_id")
     :values (get row "values")}))

(defn start-input!
  "Open a form without waiting and return its handle. Takes the options of ask-form!."
  [opts]
  (get (context/call! :input-cancel {:op :open :request (seconds-opts opts {:timeout :timeout-ms})}) "id"))

(defn poll-input!
  "Take the answer to an open form, or return nil. Use timeout seconds to wait for an answer.
   A finished answer can only be taken once."
  ([id] (poll-input! id 0))
  ([id timeout] (input-answer (context/call! :input-cancel {:op :poll :id id :wait-ms (millis timeout)}))))

(defn cancel-input!
  "Cancel a dismissable form opened by this worker in the current session."
  [id]
  (get (context/call! :input-cancel {:op :cancel :id id}) "is_cancelled"))

(defn ask-form!
  "Ask the caller to fill a form. Give :title and :nodes, and optional :timeout in seconds.
   Returns :is-submitted, :reason, :request-id and :values. Field IDs stay strings.
   Password and one-time code fields return secret handles, not plaintext."
  [opts]
  (input-answer (context/call! :ask-form (seconds-opts opts {:timeout :timeout-ms}))))

(defn reveal-secret
  "Read the plaintext behind an opaque handle, or nil if it is gone. Do not log it."
  [handle]
  (context/call! :secret-reveal handle))

(defn forget-secret!
  "Remove an opaque handle from the Vis secret cache."
  [handle]
  (context/call! :secret-forget handle))

(defn- private-directory!
  [^java.nio.file.Path path links]
  (when (and path (not (Files/exists path links)))
    (private-directory! (.getParent path) links)
    (Files/createDirectory path
                           (into-array FileAttribute
                                       [(PosixFilePermissions/asFileAttribute
                                          (PosixFilePermissions/fromString "rwx------"))]))))

(defn write-secret-file!
  "Replace a file with secret text. Only the owner can read the new file.
   Requires a filesystem that supports POSIX permissions."
  [path text]
  (let [links
        (make-array LinkOption 0)

        path
        (.toAbsolutePath (.toPath (io/file path)))

        target
        (if (Files/isSymbolicLink path) (.toRealPath path links) path)

        dir
        (.getParent target)]

    (private-directory! dir links)
    (let [tmp (Files/createTempFile dir
                                    ".vis-secret-"
                                    ".tmp"
                                    (into-array FileAttribute
                                                [(PosixFilePermissions/asFileAttribute
                                                   (PosixFilePermissions/fromString
                                                     "rw-------"))]))]
      (try (Files/writeString tmp text (make-array OpenOption 0))
           (Files/move tmp
                       target
                       (into-array CopyOption
                                   [StandardCopyOption/ATOMIC_MOVE
                                    StandardCopyOption/REPLACE_EXISTING]))
           nil
           (finally (Files/deleteIfExists tmp))))))

(defn call-tool!
  "Call an active tool in the current session by symbol or name, with args and optional options.
   Returns its wire value. Calls can nest, up to the worker call depth limit."
  ([tool args] (call-tool! tool args {}))
  ([tool args opts]
   (context/call! :tool-call [(if (keyword? tool) (subs (str tool) 1) (str tool)) args opts])))

(defn- attachment-value
  [row]
  (cond-> (speech-value row)
    (get row "kind")
    (update :kind keyword)

    (get row "audience")
    (update :audience keyword)))

(defn publish-attachment!
  "Publish bytes or a file path and return a descriptor map. Options include
   :filename, :media-type, :kind, :label and :audience."
  ([source] (publish-attachment! source {}))
  ([source opts]
   (attachment-value (if (bytes? source) (attach-bytes! source opts) (attach-file! source opts)))))

(defn upload-attachment!
  "Stage bytes for use in a later turn in the calling session. Returns the upload ID and size."
  [^bytes data {:keys [filename media-type]}]
  (speech-value (context/call! :attachment-upload
                       {:base64 (.encodeToString (Base64/getEncoder) data)
                        :filename filename
                        :media-type media-type})))

(defn list-attachments
  "List the descriptors for attachments in this session, optionally with one filename."
  ([] (list-attachments nil))
  ([filename] (mapv attachment-value (context/call! :attachment-list filename))))

(defn get-attachment
  "Read an attachment descriptor by ID or filename, with an optional version."
  ([target] (get-attachment target nil))
  ([target version] (attachment-value (context/call! :attachment-get [target version]))))

(defn read-attachment
  "Read the bytes of an attachment by ID or filename, with an optional version."
  ([target] (read-attachment target nil))
  ([target version]
   (.decode (Base64/getDecoder) ^String (context/call! :attachment-read [target version]))))

(defn show-attachment!
  "Show an image attachment again in the current output."
  ([target] (show-attachment! target nil))
  ([target version]
   (let [[id filename media-type size] (context/call! :attachment-show [target version])]
     {:id id :filename filename :media-type media-type :size size})))
