(ns vis-greeter.callbacks (:require [vis :as vis]))

(def ^:private last-event (atom nil))

(vis/defasync- activation [env] (= "tui" (get env "channel")))
(vis/defasync- prompt [env] (str "Use this session root: " (get env "session_root")))
(vis/defasync- context [env] {:sdk-context {:seen-session (get env "session_id")}})
(vis/defasync- slash-commands--bbsdk-greet [event]
  (let [[person] (get event "args")]
    (case person
      "fail" (throw (ex-info "Command failed." {}))
      "slow" (Thread/sleep 60000)
      {:title (str "Hello, " person "!") :data (select-keys event ["raw" "channel"])})))
(vis/defasync- hooks--syntax [{[code] "args"}]
  (case code
    "error" (throw (ex-info "Guard failed." {}))
    "block" {:marker :block :reason "Invalid syntax."}
    {:marker :env :env {"VIS_SYNTAX_CHECKED" "yes"}}))
(vis/defasync- hooks--bb-syntax [{[{code "code"}] "args"}]
  (when (= "(println :blocked)" code)
    {:marker :block :reason "The Babashka guard refused this block."}))
(vis/defasync- hooks--fs [{path "path"}]
  (case path
    "/blocked" {:marker :block :reason "Path is blocked."}
    "/broken" (throw (ex-info "Gate failed." {}))
    nil))
(vis/defasync- hooks--remember [event] (reset! last-event event))
(vis/defasync- last-run [] @last-event)
(vis/defasync- hooks--answer
  "Check the final answer."
  [event]
  (when (= "missing" (get-in event ["answer" "answer"]))
    {:reject true :message "Add the requested result."}))
(vis/defasync- hooks--kickoff [{provider "provider"}]
  {:llm-headers {"X-Vis-Test" (get provider "id")}})
