(ns vis.ui.toggle
  (:require [vis.internal.view-schema :as schema]))

(defn option
  "Build a toggle option with a given display label."
  ([value label] (option value label nil))
  ([value label opts]
   (schema/without-nils (assoc (schema/options opts) :value value :label (or label value)))))
