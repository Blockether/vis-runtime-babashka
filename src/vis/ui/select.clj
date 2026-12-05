(ns vis.ui.select)

(defn option
  "Build a select option. The value also shows as its label if no label is given."
  ([value] (option value nil))
  ([value label] (into {} (remove (comp nil? val)) {:value value :label label})))
