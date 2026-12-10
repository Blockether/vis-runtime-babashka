(ns vis-greeter.core (:require [vis :as vis]))

(vis/defasync greet
  "Return a greeting for a name."
  [name]
  (str "Hello, " name "!"))
