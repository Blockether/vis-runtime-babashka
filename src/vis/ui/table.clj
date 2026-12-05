(ns vis.ui.table
  (:require [vis.internal.view-schema :as schema]))

(defn column
  "Build a table column. Give a label and optional alignment."
  ([id label] (column id label nil))
  ([id label opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :label label))))

(defn group
  "Build a row group. Use its ID as the :parent of a row."
  ([id label] (group id label nil))
  ([id label opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :label label))))

(defn row
  "Build a row with text cells in column order."
  ([id cells] (row id cells nil))
  ([id cells opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :cells (mapv str cells)))))
