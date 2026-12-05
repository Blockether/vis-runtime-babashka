(ns vis.ui.canvas
  (:require [clojure.string :as str]
            [vis.internal.media-source :as source]
            [vis.internal.view-schema :as schema]))

(defn edge
  "Build an arrow from an item ID. Give optional arrow fields in opts."
  ([from] (edge from nil))
  ([from opts] (schema/without-nils (assoc (schema/options opts) :from (str from)))))

(defn- arrow-id [edge]
  (or (:from edge) (get edge "from")))

(defn- keep-last-arrows [edges]
  (if (every? (comp string? arrow-id) edges)
    (let [ids (mapv #(str/trim (arrow-id %)) edges)]
      (mapv (zipmap ids edges) (distinct ids)))
    edges))

(defn- arrows [after edges]
  (when (some? edges)
    (throw (ex-info "use after or edges, not both" {:media-error "ValueError"})))
  (let [items (cond
                (or (string? after) (map? after)) [after]
                (coll? after) after
                :else (throw (ex-info "after must be a collection" {:media-error "TypeError"})))]
    (keep-last-arrows
     (mapv (fn [index item]
             (cond
               (string? item) (edge item)
               (map? item) item
               :else (throw (ex-info (str "after[" index "] must be an item ID or an arrow")
                                     {:media-error "TypeError"}))))
           (range) items))))

(defn card
  "Build a canvas item. Set :after to item IDs or arrows, or use explicit :edges."
  ([id title] (card id title nil))
  ([id title opts]
   (let [{:keys [after edges] :as opts} (schema/options opts)]
     (schema/without-nils
      (cond-> (assoc (dissoc opts :after) :id (str id) :title (str title))
        (some? after) (assoc :edges (not-empty (arrows after edges))))))))

(defn frame
  "Build a frame that groups canvas items."
  ([id title] (frame id title nil))
  ([id title opts] (card id title (assoc (schema/options opts) :kind "frame"))))

(defn note
  "Build a note. Put its content in :text."
  ([id title] (note id title nil))
  ([id title opts] (card id title (assoc (schema/options opts) :kind "note"))))

(defn picture
  "Build picture fields for a canvas item from bytes or a file path. Give alt text."
  ([value alt] (picture value alt nil))
  ([value alt opts]
   (let [{:keys [fit media-type]} (schema/options opts)]
     (source/request "picture" (cond-> (assoc (source/source value) "canvas" (cond-> {"alt" alt} fit (assoc "fit" fit)))
                                 media-type (assoc "media_type" media-type))))))

(defn shape
  "Build a shape. Set :shape to change its outline."
  ([id title] (shape id title nil))
  ([id title opts] (card id title (assoc (schema/options opts) :kind "shape"))))

(defn text
  "Build a text label. Add a second line in :text."
  ([id title] (text id title nil))
  ([id title opts] (card id title (assoc (schema/options opts) :kind "text"))))
