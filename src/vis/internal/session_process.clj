(ns vis.internal.session-process
  "Babashka process APIs backed by owned Vis shell tasks. Sessions only."
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.java.shell :as java-shell]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream InputStream OutputStream StringReader]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(def ^:dynamic *call* nil)

(defn- require-shell! []
  (when-not *call*
    (throw (ex-info "The shell tool is off in this session; process APIs cannot run."
                    {:code "shell_disabled"}))))

(defn- host [name args]
  (require-shell!)
  (*call* (str "session." name) args))

(defn- operation [handle op options]
  (host "shell_operation" {:handle handle :operation op :options options}))

(defn- live? [snapshot]
  (contains? #{nil "starting" "running"} (get snapshot "status")))

(defn- wait! [{:keys [handle snapshot]}]
  (loop []
    (if (live? @snapshot)
      (do (when-let [done (get-in (host "shell_wait" {:handles [handle] :timeout 600}) ["finished" 0 "snapshot"])]
            (reset! snapshot done))
          (recur))
      @snapshot)))

(defn- text! [task stream]
  (let [snapshot (wait! task)]
    (if (or (pos? (get snapshot (str stream "_omitted_chars") 0))
            (and (= stream "out") (false? (get snapshot "is_eof"))))
      (operation (:handle task) "logs" {:stream stream :offset 0 :max_pages 1000000})
      (get snapshot stream ""))))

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

(def ^:private windows? (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- quote-word [word]
  (str "'" (if windows?
             (str/replace (str word) #"['‘’‚‛]" #(str % %))
             (str/replace (str word) "'" "'\"'\"'")) "'"))

(defn- command [cmd]
  (let [words (if (string? cmd) (process/tokenize cmd) cmd)]
    (when-not (seq words) (throw (ex-info "Give a command to run." {:code "invalid_args"})))
    (str (when windows? "& ")
         (str/join " " (map quote-word words)))))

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
        options (cond-> {:command (command cmd) :id (str "process-" (random-uuid))}
                  dir (assoc :cwd (str dir))
                  (seq env) (assoc :env env)
                  pipe? (assoc :is_stdin_open true)
                  (and (some? in) (not= :closed in)) (assoc :stdin (input-option in in-enc)))
        _ (when pre-start-fn (pre-start-fn {:cmd cmd}))
        {id "id" token "token" snapshot "snapshot"} (host "shell" {:options options})
        task {:handle {:id id :token token} :snapshot (atom snapshot)}
        pid (get snapshot "pid")
        stdin (when pipe? (input-stream task))
        stdout (deliver-output! out *out* out-file (delay (text! task (if (= err :out) "out" "stdout"))))
        stderr (deliver-output! err *err* err-file (delay (text! task "stderr")))
        result (delay (let [snapshot (wait! task)
                            result {:pid (or (get snapshot "pid") pid) :cmd cmd :in stdin
                                    :exit (or (get snapshot "exit") -9)
                                    :out (completed out stdout) :err (completed err stderr)}]
                        (when exit-fn (exit-fn result))
                        result))]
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
