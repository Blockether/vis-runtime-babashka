(ns vis.ui.app
  (:require [vis.internal.view-schema :as schema]))

(defn shortcut
  "Send an action or press a node when the user presses key. Give an action ID or a target map."
  ([key target] (shortcut key target nil))
  ([key target opts]
   (schema/without-nils (assoc (merge (schema/options opts)
                                     (if (map? target) (schema/options target) {:action target}))
                               :key (str key)))))
