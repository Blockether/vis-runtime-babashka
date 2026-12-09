(ns session-tasks
  "Project the admitted shell services to the public Task operations.")

(def ^:private operation-id "session.shell_operation")

(def ^:private wait-id "session.shell_wait")

(def ^:private operations
  {'snapshot "Read the current state of a Task."
   'send "Send input to a shell Task."
   'logs "Read a shell log page."
   'cancel "Request that a Task stop."})

(defn help-rows [ids]
  (merge (when (ids operation-id) operations)
         (when (ids wait-id) {'wait "Wait for a Task without stopping it."
                              'wait-first "Wait for any Task to finish."
                              'result "Wait for a Task and return its value."})))

(defn live
  "Wrap an admitted Task reference with the routes from its own generation."
  [ref op wait]
  (with-meta (dissoc ref "token") {:vis/task true ::live (Object.)
                                   ::general {:ref (select-keys ref ["id" "token"])
                                              :op op :wait wait}}))

(defn- owned-reference [handle]
  (get-in (meta handle) [::general :ref]))

(defn council-reference [handle]
  (when (-> handle meta ::council)
    (when-let [ref (owned-reference handle)] {"__vis_handle__" ref})))

(defn host-task [admitted row]
  (let [{:strs [id restore_key]} row]
    (if (and (string? id) (string? restore_key))
      (live (assoc (dissoc row "restore_key") "token" restore_key)
            (admitted "session.task_operation") (admitted "session.task_wait"))
      row)))

(defn council-task [admitted row]
  (vary-meta (host-task admitted row) assoc ::council true))

(defn- snapshot-value [{:strs [snapshot display]}]
  (cond-> snapshot (and (map? snapshot) display) (vary-meta assoc :vis/display display)))

(defn completed
  "Wrap a synchronous host reply without inventing a host Task reference."
  [kind value]
  (let [row {"kind" kind "state" "done"}]
    (with-meta row {:vis/task true ::live (Object.)
                    ::completed {"state" "done" "value" value}})))

(defn- completion [handle] (::completed (meta handle)))

(defn- task-route [fail! handle route]
  (let [{:keys [ref] :as data} (::routes (meta handle))]
    (when-not ref (fail! "invalid_arguments" "Give a live shell Task."))
    (if-let [invoke (get data route)]
      [ref invoke]
      (fail! "tool_not_bound" "The shell service is not bound."))))

(defn- operate [fail! handle operation opts]
  (let [[ref invoke] (task-route fail! handle :op)]
    (invoke {"handle" ref "operation" operation "options" opts})))

(defn- observe [fail! handles millis]
  (when-not (and (integer? millis) (<= 0 millis Long/MAX_VALUE))
    (fail! "TypeError" "Give a nonnegative timeout in milliseconds for Tasks."))
  (let [routes (mapv #(task-route fail! % :wait) handles)
        invoke (second (first routes))
        token (::token (meta invoke))]
    (when-not (every? #(identical? token (::token (meta (second %)))) routes)
      (fail! "stale_binding" "A shell wait binding is no longer active."))
    (invoke {"handles" (mapv first routes) "timeout" (/ (double millis) 1000.0)})))

(def ^:private foreground-wait-ms 30000)

(def ^:private background-note "Moved to the background. See session[\"shells\"].")

(defn- foreground-budget [fail! seconds]
  (if (nil? seconds)
    foreground-wait-ms
    (do
      (when-not (and (number? seconds) (Double/isFinite (double seconds)) (<= 0 seconds))
        (fail! "TypeError" "Give a finite, nonnegative number of seconds for :wait."))
      (long (Math/ceil (min foreground-wait-ms (* 1000.0 (double seconds))))))))

(defn- foreground-result [fail! handle row millis]
  (let [{:strs [done finished]} (observe fail! [handle] millis)]
    (if (seq done)
      (or (snapshot-value (first finished))
          (snapshot-value (operate fail! handle "snapshot" {})))
      ;; The host already tracks the shell. Do not spend another call after the wait.
      (let [{:strs [note] :as snapshot} (get row "snapshot")
            note (if (seq note) (str note " " background-note) background-note)]
        (assoc-in handle ["__vis_shell_task__" "snapshot"]
                  (snapshot-value {"snapshot" (assoc snapshot "note" note)
                                   "display" (str (get row "display") "\n" background-note)}))))))

(defn wrap-shell
  "Keep the admitted routes with the process reference, not in saved state."
  [invoke admitted options path-value fail!]
  (fn bash
    ([command] (if (map? command) (bash nil command) (bash command {})))
    ([command opts]
     (let [opts (options opts)
           background (get opts "background" false)
           _ (when-not (boolean? background)
               (fail! "TypeError" "Give a boolean for :background."))
           millis (when-not (or background (contains? opts "op"))
                    (foreground-budget fail! (get opts "wait")))
           opts (dissoc opts "background" "wait")
           stdin (get opts "stdin")
           ;; JSON carries text only, so stdin bytes go as base64.
           opts (cond-> opts (bytes? stdin)
                  (assoc "stdin" {"base64" (.encodeToString (java.util.Base64/getEncoder) ^bytes stdin)}))
           _ (when (and (some? command) (contains? opts "command"))
               (fail! "invalid_arguments" "Give the shell command once."))
           opts (cond-> opts (some? command) (assoc "command" command))
           op (admitted operation-id)
           wait (admitted wait-id)
           batch (admitted "session.task_wait")
           {:strs [id name token] :as row} (invoke {"options" (path-value opts)})]
       (if (and (string? id) (string? token))
         (let [ref {"id" id "token" token}
               handle (with-meta {"__vis_shell_task__" (assoc ref "kind" "shell" "name" name
                                                             "snapshot" (snapshot-value row))}
                        {:vis/task true ::routes {:ref ref :op op :wait wait} ::batch {:ref ref :wait batch}
                         ;; Even a handle without both routes must not enter a checkpoint.
                         ::live (Object.)})]
           (if (some? millis) (foreground-result fail! handle row millis) handle))
         row)))))

(defn- general-operation [fail! handle operation]
  (let [{:keys [ref op]} (::general (meta handle))]
    (if op
      (let [result (op {"handle" ref "operation" operation})]
        (if (= "snapshot" operation) (or (get result "snapshot") result) result))
      (fail! "tool_not_bound" "The Task service is not bound."))))

(defn- general-wait [fail! handles mode millis]
  (when-not (or (nil? millis) (and (integer? millis) (<= 0 millis Long/MAX_VALUE)))
    (fail! "TypeError" "Give a nonnegative timeout in milliseconds or nil."))
  (let [data (mapv #(or (::general (meta %)) (::batch (meta %))) handles)
        token #(some-> % :wait meta ::token)]
    (when-not (and (seq data) (every? #(and (:ref %) (identical? (token (first data)) (token %))) data))
      (fail! "stale_binding" "Give Tasks from the same active wait binding."))
    (if-let [invoke (:wait (first data))]
      (invoke (cond-> {"handles" (mapv :ref data) "mode" mode}
                (some? millis) (assoc "timeout_ms" millis)))
      (fail! "tool_not_bound" "The Task wait service is not bound."))))

(defn- wait-one [fail! handle millis]
  (if (::general (meta handle))
    (or (first (get (general-wait fail! [handle] "one" millis) "outcomes")) {"state" "running"})
    (let [{:strs [done finished]} (loop []
                                    (let [reply (observe fail! [handle] (or millis 1000))]
                                      (if (and (nil? millis) (seq (get reply "pending")))
                                        (recur) reply)))]
      (if-not (seq done)
        {"state" "running"}
        (let [{:strs [status note] :as snapshot} (snapshot-value (first finished))]
          (case status
            "exited" {"state" "done" "value" snapshot}
            "stopped" {"state" "cancelled" "snapshot" snapshot}
            "failed" (cond-> {"state" "failed" "snapshot" snapshot} note (assoc "error" note))
          ;; Do not invent a successful exit if the host omitted the final snapshot.
            {"state" "missing"}))))))

(defn- wait-first [fail! handles millis]
  (when-not (and (sequential? handles) (<= 1 (bounded-count 65 handles) 64))
    (fail! "invalid_arguments" "Give one to 64 Tasks."))
  (when-not (or (nil? millis) (and (integer? millis) (<= 0 millis Long/MAX_VALUE)))
    (fail! "TypeError" "Give a nonnegative timeout in milliseconds or nil."))
  (let [handles (vec handles)
        grouped (group-by #(boolean (completion (handles %))) (range (count handles)))
        ready (get grouped true)
        shell (get grouped false)
        live (mapv handles shell)
        timeout (if (seq ready) 0 millis)
        reply (when (seq live)
                (if (some #(-> % meta ::general) live)
                  (general-wait fail! live "first" timeout)
                  (observe fail! live timeout)))]
    {:done (mapv handles (sort (into (vec ready) (map shell (get reply "done")))))
     :pending (mapv handles (map shell (get reply "pending")))}))

(defn install!
  "Install legacy Task functions. A handle keeps its admitted binding tokens."
  [options fail!]
  (intern 'vis 'snapshot
          (fn [handle]
            (cond
              (completion handle) handle
              (::general (meta handle)) (general-operation fail! handle "snapshot")
              :else (snapshot-value (operate fail! handle "snapshot" {})))))
  (intern 'vis 'send (fn [handle opts] (operate fail! handle "send" (options opts))))
  (intern 'vis 'logs (fn [handle & [opts]] (operate fail! handle "logs" (options opts))))
  (intern 'vis 'cancel
          (fn [handle]
            (cond
              (completion handle) false
              (::general (meta handle)) (general-operation fail! handle "cancel")
              :else (operate fail! handle "cancel" {}))))
  (intern 'vis 'wait (fn [handle & [millis]] (or (completion handle) (wait-one fail! handle millis))))
  (intern 'vis 'wait-first (fn [handles & [millis]] (wait-first fail! handles millis)))
  (intern 'vis 'result
          (fn [handle & [millis]]
            (let [{:strs [state value error message]} (or (completion handle) (wait-one fail! handle millis))]
              (case state
                "done" value
                "detached" (general-operation fail! handle "snapshot")
                (fail! (str "task_" state) (or (when (string? error) error) message (str "Task state: " state))))))))
