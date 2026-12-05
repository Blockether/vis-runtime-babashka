(ns vis.ui.scene
  (:require [vis.internal.view-schema :as schema]))

(defn mesh
  "Build a mesh with vertex coordinates and triangular faces."
  [id vertices faces]
  {:id (str id) :vertices (mapv #(mapv double %) vertices) :faces (mapv #(mapv long %) faces)})

(defn object
  "Place an object that uses a built-in or custom mesh."
  ([id mesh] (object id mesh nil))
  ([id mesh opts] (schema/without-nils (assoc (schema/options opts) :id (str id) :mesh (str mesh)))))
