(ns vis.ui.limit
  (:require [clojure.string :as str]
            [vis.internal.view-schema :as schema]))

(defn bound
  "Read the bound on item count or text length for a node field."
  [type field]
  (let [fields (or (schema/component-fields type)
                   (throw (ex-info (str "unknown node type '" (name type) "'") {})))
        key (str/replace (name field) "-" "_")
        rule (get fields key)]
    (or (get rule "maxItems") (get rule "maxLength")
        (throw (ex-info (str "a " (name type) " node has no bound on '" key "'") {})))))

(defn fit
  "Return [kept left] for a node field."
  [items type field]
  (let [items (vec items)
        n (min (count items) (long (bound type field)))]
    [(subvec items 0 n) (- (count items) n)]))
