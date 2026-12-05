(ns vis.ui.diff
  (:require [vis.internal.view-schema :as schema]))

(defn preview
  "Add a picture, sound or video node for a changed file."
  [path node]
  (schema/without-nils {:path (str path) :node node}))
