(ns vis.ui.board
  (:require [vis.internal.view-schema :as schema]))

(defn column
  "Build a board column."
  ([id title] (column id title nil))
  ([id title opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :title (str title)))))

(defn epic
  "Build a board epic."
  ([id title] (epic id title nil))
  ([id title opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :title (str title)))))

(defn issue
  "Build an issue in a named column."
  ([id title column] (issue id title column nil))
  ([id title column opts]
   (let [opts (schema/options opts)]
     (schema/without-nils (cond-> (assoc opts :id (str id) :title (str title) :column (str column))
                           (:labels opts) (update :labels #(mapv str %)))))))

(defn person
  "Build a board person with a display name."
  ([id label] (person id label nil))
  ([id label opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :name (str label)))))
