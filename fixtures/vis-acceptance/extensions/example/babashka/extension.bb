(ns vis-greeter.core (:require [vis :as vis]))

(def vis-prompt "Call @(greeter/greet \"Ada\").")

(vis/defasync- greet
  [name]
  (str "Hello, " name "!"))
