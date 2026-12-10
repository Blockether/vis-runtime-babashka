(ns vis.internal.view-schema
  "Read field defaults and media rules from the Vis contract.
  The builders are hand-written in vis.ui and its subnamespaces."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private definitions
  (delay (get (json/parse-string-strict (slurp (io/resource "vis/internal/view.json") :encoding "UTF-8")) "$defs")))

(def ^:private components
  (delay (into {} (map (fn [{:strs [properties]}]
                         [(get-in properties ["type" "const"]) properties]))
               (get-in @definitions ["component" "oneOf"]))))

(defn component-fields [type]
  (get @components (name type)))

(defn item-fields [shape]
  (get-in @definitions [(name shape) "properties"]))

(defn source-rule [shape field]
  (get-in @definitions [(name shape) "x-vis-source" field]))

(defn field-key [key]
  (keyword (str/replace (name key) "_" "-")))

(defn options [opts]
  (update-keys (or opts {}) field-key))

(defn known-fields [fields & names]
  (into {} (keep (fn [key]
                   (when-let [[_ value] (find (get fields (str/replace (name key) "-" "_")) "default")]
                     [key value]))) names))

(defn without-nils [m]
  (into {} (remove (comp nil? val)) m))
