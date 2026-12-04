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

(defn- snapshot-value [{:strs [snapshot display]}]
  (cond-> snapshot (and (map? snapshot) display) (vary-meta assoc :vis/display display)))

(defn wrap-bash
  "Keep the admitted routes with the process reference, not in saved state."
  [invoke admitted options path-value fail!]
  (fn bash
    ([command] (if (map? command) (bash nil command) (bash command {})))
    ([command opts]
     (let [opts (options opts)
           _ (when (and (some? command) (contains? opts "command"))
               (fail! "invalid_arguments" "Give the shell command once."))
           opts (cond-> opts (some? command) (assoc "command" command))
           op (admitted operation-id)
           wait (admitted wait-id)
           {:strs [id name token] :as row} (invoke {"options" (path-value opts)})]
       (if (and (string? id) (string? token))
         (let [ref {"id" id "token" token}]
           (with-meta {"__vis_shell_task__" (assoc ref "kind" "bash" "name" name
                                                   "snapshot" (snapshot-value row))}
             {:vis/task true ::routes {:ref ref :op op :wait wait}
              ;; Even a handle without both routes must not enter a checkpoint.
              ::live (Object.)}))
         row)))))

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

(defn- wait-one [fail! handle millis]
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
          {"state" "missing"})))))

(defn- wait-first [fail! handles millis]
  (when-not (and (sequential? handles) (<= 1 (bounded-count 65 handles) 64))
    (fail! "invalid_arguments" "Give one to 64 Tasks."))
  (when-not (and (integer? millis) (<= 0 millis Long/MAX_VALUE))
    (fail! "TypeError" "Give a nonnegative timeout in milliseconds for Tasks."))
  (let [handles (vec handles)
        grouped (group-by #(boolean (completion (handles %))) (range (count handles)))
        ready (get grouped true)
        shell (get grouped false)
        reply (when (seq shell) (observe fail! (mapv handles shell) (if (seq ready) 0 millis)))]
    {:done (mapv handles (sort (into (vec ready) (map shell (get reply "done")))))
     :pending (mapv handles (map shell (get reply "pending")))}))

(defn install!
  "Install legacy Task functions. A handle keeps its admitted binding tokens."
  [options fail!]
  (intern 'vis 'snapshot (fn [handle] (if (completion handle) handle (snapshot-value (operate fail! handle "snapshot" {})))))
  (intern 'vis 'send (fn [handle opts] (operate fail! handle "send" (options opts))))
  (intern 'vis 'logs (fn [handle & [opts]] (operate fail! handle "logs" (options opts))))
  (intern 'vis 'cancel (fn [handle] (if (completion handle) false (operate fail! handle "cancel" {}))))
  (intern 'vis 'wait (fn [handle & [millis]] (or (completion handle) (wait-one fail! handle millis))))
  (intern 'vis 'wait-first (fn [handles & [millis]] (wait-first fail! handles millis)))
  (intern 'vis 'result
          (fn [handle & [millis]]
            (let [{:strs [state value error]} (or (completion handle) (wait-one fail! handle millis))]
              (if (= "done" state)
                value
                (fail! (str "task_" state) (or error (str "Task state: " state))))))))
