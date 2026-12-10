(ns fixture.core (:require [vis :as vis]))

(defn public-helper [name] (str "Hello, " name))

(vis/defasync- hello--greet
  "Return a greeting."
  [name {:keys [punctuation]}]
  (str (public-helper name) punctuation))

(vis/defasync- echo [value] value)
