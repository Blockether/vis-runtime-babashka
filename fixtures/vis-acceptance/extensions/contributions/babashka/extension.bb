(ns vis-bb-contributions
  (:require [vis :as vis]
            [vis.ui :as ui]))

(vis/defasync- apps--review [{:strs [key session_id]}]
  (vis/live! (cond-> {:op "open"
                       :view (ui/app "Review" {:key key} (ui/button "go" "Go"))
                       :on-event :press-button
                       :hooks {"reload" (str "apps/" key)}}
               (nil? session_id) (assoc-in [:view :scope] "global"))))

(vis/defasync- app-actions--press-button [{:strs [event]}]
  (vis/live! {:op "patch" :view-id (get event "view_id")
              :nodes [(ui/button "done" "Done")]}))

(vis/defasync- automations--manual [{:strs [request session_root]}]
  (str request " in " session_root))

(vis/defasync- providers--bb-test--get-token-fn [_]
  {:token "test-token" :api-style "openai_responses"})

(vis/defasync- providers--bb-test--auth-fn [_]
  (vis/auth-print! "Sign in.")
  "ok")

(vis/defasync- network-filters--0 [{:strs [path status]}]
  (cond (= "/fail" path) (throw (ex-info "Filter failed." {}))
        (= 418 status) {:marker "block" :reason "Blocked response."}))

(vis/defasync- settings--current--read [_] (vis/state-get :current))
(vis/defasync- settings--current--write [{:strs [value]}] (vis/state-set! :current value))
(vis/defasync- settings--preference--on-change [{:strs [scope old new]}]
  (vis/state-set! :changed [scope old new]))
(vis/defasync- setting-state [] [(vis/setting :current) (vis/state-get :changed)])

(vis/defasync- apps--global-review [event] @(apps--review event))
