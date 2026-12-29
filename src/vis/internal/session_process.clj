(ns vis.internal.session-process
  "Babashka process APIs backed by owned Vis shell tasks. Sessions only."
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.java.shell :as java-shell]
            [clojure.string :as str]
            [session-results :as results]
            [vis.internal.shell-text :as shell-text])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream InputStream OutputStream StringReader]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(def ^:dynamic *call* nil)

(def ^:private windows? (str/starts-with? (System/getProperty "os.name") "Windows"))
(def shell-name (if windows? "powershell" "bash"))

(defn- require-shell! []
  (when-not *call*
    (throw (ex-info "The shell tool is off in this session; process APIs cannot run."
                    {:code "shell_disabled"}))))

(defn- host
  "Call a service of the shell. `part` is what its name has after the shell name."
  [part args]
  (require-shell!)
  (let [value (*call* (str shell-name part) args)]
    (if-let [error (get value "__vis_file_error__")]
      (throw (ex-info (get error "message") {:code (get error "kind")}))
      value)))

(defn- operation [handle op options]
  (host "_operation" {:handle handle :operation op :options options}))

(defn- service
  "Call an operation that names its own task instead of holding a handle."
  [op options]
  (host "_operation" {:operation op :options options}))

(defn- task-id [id]
  (when-not (and (string? id) (not (str/blank? id)))
    (throw (ex-info "Give the shell task ID that list returned." {:code "invalid_args"})))
  id)

(defn- recorded
  "The task behind a shell descriptor, with the handle that later operations use."
  [descriptor]
  (let [{id "id" token "token" snapshot "snapshot"} descriptor]
    (when-not (and (string? id) (string? token))
      (throw (ex-info "The shell reply has no ID and token." {:code "invalid_shell"})))
    {:handle {:id id :token token} :snapshot (atom (or snapshot {})) :texts (atom {})}))

(defn- live? [snapshot]
  (contains? #{nil "starting" "running"} (get snapshot "status")))

(defn- wait! [{:keys [handle snapshot]}]
  (loop []
    (if (live? @snapshot)
      (do (when-let [done (get-in (host "_wait" {:handles [handle] :timeout 600}) ["finished" 0 "snapshot"])]
            (reset! snapshot done))
          (recur))
      @snapshot)))

(defn- text
  "The whole text of stdout or stderr. A running command is read again each time."
  [{:keys [handle snapshot texts]} stream]
  (let [shown @snapshot running? (live? shown)]
    (or (get @texts stream)
        (when-not (or running? (pos? (get shown (str stream "_omitted_chars") 0)))
          (get shown stream ""))
        (let [whole (shell-text/whole #(operation handle "read_text" %) stream)]
          (when-not running? (swap! texts assoc stream whole))
          whole))))

(defn- text! [task stream]
  (wait! task)
  (text task stream))

(defn- merged!
  "Both streams in the order of their bytes. Only a byte read has that order."
  [{:keys [handle] :as task}]
  (wait! task)
  (let [raw (ByteArrayOutputStream.)]
    (loop [offset 0]
      (let [{:strs [base64 next eof]} (operation handle "read_bytes" {:stream "out" :offset offset})]
        (.writeBytes raw (.decode (Base64/getDecoder) ^String base64))
        (if (or eof (<= next offset))
          (.toString raw StandardCharsets/UTF_8)
          (recur next))))))

(defn- stream [text]
  (let [source (delay (ByteArrayInputStream. (.getBytes ^String @text StandardCharsets/UTF_8)))]
    (proxy [InputStream] []
      (read
        ([] (.read ^InputStream @source))
        ([buf] (.read ^InputStream @source buf))
        ([buf off len] (.read ^InputStream @source buf off len)))
      (available [] (if (realized? source) (.available ^InputStream @source) 0))
      (close [] (when (realized? source) (.close ^InputStream @source))))))

(defn- utf8-end [^bytes raw]
  ;; A Writer can split a UTF-8 character at its buffer boundary.
  (let [end (alength raw)]
    (loop [at (dec end)]
      (if (or (neg? at) (>= (- end at) 5))
        end
        (let [b (bit-and 255 (aget raw at))]
          (if (= 128 (bit-and 192 b))
            (recur (dec at))
            (let [size (cond (<= 194 b 223) 2 (<= 224 b 239) 3 (<= 240 b 244) 4 :else 1)]
              (if (> (+ at size) end) at end))))))))

(defn- refresh! [{:keys [handle snapshot]}]
  (reset! snapshot (get (operation handle "snapshot" {}) "snapshot")))

(defn- input-stream [{:keys [handle snapshot] :as task}]
  (let [pending (atom (byte-array 0))
        send! (fn [text last?]
                (if (live? @snapshot)
                  (try (operation handle "send" {:text text :is_enter false :is_last last?})
                       (catch clojure.lang.ExceptionInfo e
                         ;; The task may finish before an otherwise empty close reaches the host.
                         (when (or (not last?) (seq text) (live? (refresh! task))) (throw e))))
                  (when (seq text) (throw (java.io.IOException. "Process input is closed.")))))
        write! (fn [^bytes buf off len]
                 (let [^bytes tail @pending]
                   (when-not tail (throw (java.io.IOException. "Process input is closed.")))
                   (let [n (alength tail) raw (byte-array (+ n len))]
                     (System/arraycopy tail 0 raw 0 n)
                     (System/arraycopy buf off raw n len)
                     (let [end (utf8-end raw)]
                       (when (pos? end) (send! (String. raw 0 end StandardCharsets/UTF_8) false))
                       (reset! pending (java.util.Arrays/copyOfRange raw end (alength raw)))))))]
    (proxy [OutputStream] []
      (write
        ([raw] (if (number? raw) (write! (byte-array [(unchecked-byte raw)]) 0 1)
                   (write! raw 0 (alength ^bytes raw))))
        ([raw off len] (write! raw off len)))
      (flush [] nil)
      (close [] (when-let [^bytes tail @pending]
                  (reset! pending nil)
                  (send! (String. tail StandardCharsets/UTF_8) true))))))


(defn- argv [cmd]
  (let [words (if (string? cmd) (process/tokenize cmd) cmd)]
    (when-not (seq words) (throw (ex-info "Give a command to run." {:code "invalid_args"})))
    (mapv str words)))

(defn- input-option [input encoding]
  (let [text (cond
               (string? input) input
               (= :inherit input) (slurp *in*)
               (not (bytes? input)) (slurp input :encoding (or encoding "UTF-8")))]
    ;; These two strings used to name input modes in the shell tool.
    (if (and text (not (#{"tty" "null"} text)))
      text
      {:base64 (.encodeToString (Base64/getEncoder)
                               ^bytes (if text (.getBytes ^String text StandardCharsets/UTF_8) input))})))

(defn- deliver-output! [spec sink file text]
  (case spec
    nil (stream text)
    (:string :bytes) text
    (:discard :out) nil
    (delay (let [data @text]
             (case spec
               :inherit (do (.write ^java.io.Writer sink ^String data) (.flush ^java.io.Writer sink))
               :append (spit file data :append true)
               :write (spit file data)
               (with-open [r (StringReader. data)] (io/copy r spec)))
             nil))))

(defrecord ShellProcess [pid in out err cmd]
  clojure.lang.IDeref
  (deref [this] @(::result (meta this))))

(defn- completed [spec result]
  (cond
    (= :bytes spec) (.getBytes ^String @result StandardCharsets/UTF_8)
    (delay? result) @result
    :else result))

(defn- process* [{:keys [cmd opts prev]}]
  (require-shell!)
  (when (or prev (:prev opts))
    (throw (ex-info "Process pipelines are not supported. Use the Vis shell tool." {:code "unsupported_process"})))
  (let [opts (merge (select-keys process/*defaults* [:dir :env :extra-env :in :out :err])
                    (when (:inherit opts) {:in :inherit :out :inherit :err :inherit}) opts)
        {:keys [dir env extra-env in in-enc out err out-file err-file pre-start-fn exit-fn]} opts
        pipe? (nil? in)
        env (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) (str v)])) (merge env extra-env))
        options (cond-> {:argv (argv cmd)}
                  dir (assoc :cwd (str dir))
                  (seq env) (assoc :env env)
                  pipe? (assoc :is_stdin_open true)
                  (and (some? in) (not= :closed in)) (assoc :stdin (input-option in in-enc)))
        _ (when pre-start-fn (pre-start-fn {:cmd cmd}))
        task (recorded (host "" {:options options}))
        pid (get-in @(:snapshot task) ["pid"])
        stdin (when pipe? (input-stream task))
        stdout (deliver-output! out *out* out-file (delay (if (= err :out) (merged! task) (text! task "stdout"))))
        stderr (deliver-output! err *err* err-file (delay (text! task "stderr")))
        result (delay (let [snapshot (wait! task)
                            value {:pid (or (get snapshot "pid") pid) :cmd cmd :in stdin
                                   :exit (or (get snapshot "exit") -9)
                                   :out (completed out stdout) :err (completed err stderr)}]
                        (when exit-fn (exit-fn value))
                        (results/hint "bash" value)))]
    (with-meta (->ShellProcess pid stdin stdout stderr cmd) {::task task ::result result})))

(defn- process [& args]
  (require-shell!)
  (process* (process/parse-args args)))

(defn- run [defaults args]
  (require-shell!)
  (let [spec (process/parse-args args)]
    @(process* (update spec :opts #(merge defaults %)))))

(defn- sh [& args]
  (run {:in :closed :out :string :err :string} args))

(defn- shell [& args]
  (require-shell!)
  (let [{:keys [opts] :as spec} (process/parse-args args)
        result @(process* (assoc spec :opts (merge {:in :inherit :out :inherit :err :inherit} opts)))]
    (if (or (:continue opts) (zero? (:exit result)))
      result
      (throw (ex-info (or (:err result) "Process failed.") (assoc result :type :babashka.process/error))))))

(defn- java-sh [& args]
  (require-shell!)
  (let [[cmd tail] (split-with string? args)
        {:keys [in in-enc out-enc dir env] :or {dir java-shell/*sh-dir* env java-shell/*sh-env*}} (apply hash-map tail)]
    (select-keys @(process* {:cmd cmd :opts {:dir dir :env env :in (or in :closed) :in-enc in-enc
                                             :out (if (= :bytes out-enc) :bytes :string) :err :string}})
                 [:exit :out :err])))

(defn- alive? [proc]
  (let [{:keys [snapshot] :as task} (::task (meta proc))]
    (boolean (and snapshot (live? @snapshot) (live? (refresh! task))))))

(defn- destroy [proc]
  (when-let [handle (:handle (::task (meta proc)))]
    (operation handle "cancel" {})))

(defn- unsupported [& _]
  (require-shell!)
  (throw (ex-info "Direct process builders, pipelines, and exec are not supported. Use the Vis shell tool."
                  {:code "unsupported_process"})))

(defn install! []
  (doseq [[v f] {#'process/process process #'process/process* process* #'process/sh sh
                 #'process/shell shell #'java-shell/sh java-sh #'process/alive? alive?
                 #'process/destroy destroy #'process/destroy-tree destroy #'process/pb unsupported
                 #'process/start unsupported #'process/pipeline unsupported #'process/exec unsupported}]
    (alter-var-root v (constantly f))))

(defn- duration! [seconds]
  (when-not (or (nil? seconds)
                (and (number? seconds) (Double/isFinite (double seconds)) (not (neg? seconds))))
    (throw (ex-info "Wait must be nonnegative and finite, or nil." {:code "invalid_args"}))))

(defn- task-of [job]
  (or (::task (meta job))
      (throw (ex-info "Expected a shell task." {:code "invalid_args"}))))

(defn- pending? [job] (live? @(:snapshot (task-of job))))

(defn- wait-jobs
  ([jobs] (wait-jobs jobs {}))
  ([jobs {:keys [timeout mode] :or {mode :first}}]
   (duration! timeout)
   (when-not (and (<= 1 (count jobs) 64) (#{:first :all} mode))
     (throw (ex-info "Use :first or :all with 1 to 64 tasks." {:code "invalid_args"})))
   (let [start (System/nanoTime)
         result #(results/hint "bash_wait" {:done (filterv (complement pending?) jobs)
                                            :pending (filterv pending? jobs)})]
     (loop [left timeout]
       (let [{:keys [done pending] :as current} (result)]
         (if (or (empty? pending) (and (= mode :first) (seq done)))
           current
           (let [step (min 600 (or left 600))
                 tasks (mapv task-of pending)
                 reply (host "_wait" {:handles (mapv :handle tasks) :timeout step :steerable true})
                 remaining (when timeout (- timeout (/ (- (System/nanoTime) start) 1e9)))]
             (doseq [[i row] (map vector (get reply "done") (get reply "finished"))]
               (reset! (:snapshot (tasks i)) (get row "snapshot")))
             (if (or (true? (get reply "steered"))
                     (and remaining (or (not (pos? remaining))
                                        (and (= step left) (empty? (get reply "done"))))))
               (result)
               (recur remaining)))))))))

(defrecord ShellJob [pid command task]
  clojure.lang.IDeref
  (deref [_]
    (let [snapshot (wait! task)]
      (results/hint "bash" {:pid (get snapshot "pid") :exit (or (get snapshot "exit") -9)
                            :stdout (text task "stdout") :stderr (text task "stderr")}))))

(defmethod print-method ShellJob [job ^java.io.Writer w]
  ;; A finished job prints as its result, so `(println (bash "git status"))` is enough.
  (if (live? @(:snapshot (:task job)))
    (.write w ^String (str "running · pid " (:pid job)
                           (when-let [command (:command job)] (str " · " command))))
    (print-method @job w)))

(defn- shell-job
  "The task of a handle. Without a command it prints the one the host recorded."
  [command task]
  (with-meta (->ShellJob (get-in @(:snapshot task) ["pid"])
                         (or command (get-in @(:snapshot task) ["command"]))
                         task)
    {::task task}))

(defn- start-job
  ([command] (start-job command {}))
  ([command {:keys [wait tty stdin-open] :or {wait 10} :as opts}]
   (duration! wait)
   (let [options (cond-> (assoc (dissoc opts :wait :tty :stdin-open) :command command)
                   tty (assoc :is_tty true)
                   stdin-open (assoc :is_stdin_open true))
         job (shell-job command (recorded (host "" {:options options})))]
     (when (not= 0 wait) (wait-jobs [job] {:timeout wait}))
     job)))

(defn- list-tasks
  "Return IDs by default or summary maps with :summary true.
   The host validates options and applies :status, :offset and :limit in order."
  ([] (list-tasks {}))
  ([opts]
   (when-not (and (map? opts) (every? keyword? (keys opts)))
     (throw (ex-info "Give the list options as one keyword map." {:code "invalid_args"})))
   (let [rows (service "list" opts)
         row? (if (true? (:summary opts)) map? #(and (string? %) (not (str/blank? %))))]
     (when-not (and (vector? rows) (every? row? rows))
       (throw (ex-info "Unexpected shell list result." {:code "invalid_shell"})))
     rows)))

(defn- get-task [id]
  (shell-job nil (recorded (service "get" {:id (task-id id)}))))

(defn- remove-task
  "Drop the record and the log of a finished task. The host refuses a live one."
  [id]
  (let [removed (service "remove" {:id (task-id id)})]
    (when-not (boolean? removed)
      (throw (ex-info "The shell remove did not report a result." {:code "invalid_shell"})))
    removed))

(defn- output
  "The whole output so far, also while the job runs."
  [job]
  (let [task (task-of job)]
    {:stdout (text task "stdout") :stderr (text task "stderr")}))

(def shell-api
  {[] start-job
   ["list"] list-tasks
   ["get"] get-task
   ["remove"] remove-task
   ["wait"] wait-jobs
   ["output"] output
   ["send"] (fn [job text & [opts]]
              (operation (:handle (task-of job)) "send"
                         {:text text :is_enter false :is_last (boolean (:eof opts))}))
   ["cancel"] (fn [job] (operation (:handle (task-of job)) "cancel" {}))})
