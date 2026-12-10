(ns vis.ui
  "Build Vis view declarations as Clojure maps."
  (:refer-clojure :exclude [compare])
  (:require [clojure.string :as str]
            [vis.internal.media-source :as source]
            [vis.internal.view-schema :as schema]))

(defn node
  "Build a node from its contract type, ID and options. Node options include :when, :bind and :hint."
  ([type id] (node type id {}))
  ([type id opts] (assoc (schema/options opts) :type (name type) :id (str id))))

(defn- component [type id opts fields]
  (let [opts (schema/options opts)
        values (schema/without-nils (merge opts fields))]
    (node type id (cond-> values (contains? opts :when) (assoc :when (:when opts))))))

(defn- defaults [type & fields]
  (apply schema/known-fields (schema/component-fields type) fields))

(defn- input [type id opts]
  (assoc (dissoc (schema/options opts) :id) :type (name type) :name (str id)))

(defn- options-and-nodes [nodes]
  (let [node (first nodes)]
    (if (and (map? node) (not (or (:type node) (get node "type"))))
      [(schema/options node) (rest nodes)]
      [{} nodes])))

(defn app
  "Build an app from a title, optional opts, and body nodes.
  Use :state for local state. Header nodes need IDs."
  [title & nodes]
  (let [[opts nodes] (options-and-nodes nodes)
        header (when-some [nodes (:header opts)]
                 (mapv (fn [node]
                         (let [{:keys [id name] :as node} (schema/options node)
                               id (or id name)]
                           (when (or (nil? id) (= "" id))
                             (throw (ex-info "Each vis.ui.app header node needs an id." {})))
                           (assoc node :id (str id)))) nodes))]
    (cond-> (reduce (fn [app field]
                      (if-some [value (get app field)] (assoc app field (str value)) app))
                    (assoc (dissoc opts :header) :placement "attachment" :title (str title)
                           :nodes (into (or header []) nodes))
                    [:description :key :settings-name])
      header (assoc :header (mapv :id header)))))

(defn avatar
  "Show initials for a name. Use :tone or :size in opts."
  ([id text] (avatar id text nil))
  ([id text opts] (component :avatar id opts {:text (str text)})))

(defn badge
  "Show short labels. Each badge has an ID, a label, and an optional tone."
  ([id badges] (badge id badges nil))
  ([id badges opts] (component :badge id opts {:badges (some-> badges vec)})))

(defn button
  "Add a button. Run :on actions on press. Set :is-local to skip the activate event.
  A sort action is {\"$sort\" [state-path key]}."
  ([id label] (button id label nil))
  ([id label opts] (component :button id (merge (defaults :button :is-disabled) (schema/options opts))
                              {:label (str label)})))

(defn canvas
  "Show cards and edges on a canvas."
  ([id cards] (canvas id cards nil))
  ([id cards opts]
   (component :canvas id (merge {:cards []} (schema/options opts))
              (when cards {:cards (vec cards)}))))

(defn card
  "Show a titled card. Add :text, :tone or :meta in opts."
  ([id title] (card id title nil))
  ([id title opts] (component :card id opts {:title (str title)})))

(defn chart
  "Show labelled numeric series as bars or lines."
  ([id series] (chart id series nil))
  ([id series opts] (component :chart id opts {:series (some-> series vec)})))

(defn checkbox
  "Add a checkbox that returns true or false."
  ([id] (checkbox id nil))
  ([id opts] (input :checkbox id opts)))

(defn code
  "Show code as text. It does not execute."
  ([id text] (code id text nil))
  ([id text opts] (component :code id opts {:text (str text)})))

(defn collapsible
  "Show children in a section that can open and close."
  ([id label children] (collapsible id label children nil))
  ([id label children opts]
   (component :collapsible id (merge (defaults :collapsible :default-expanded) (schema/options opts))
              {:label (str label) :children (some-> children vec)})))

(defn compare
  "Show labelled values on separate rows."
  ([id rows] (compare id rows nil))
  ([id rows opts] (component :compare id opts {:rows (some-> rows vec)})))

(defn datetime
  "Add a date or time field. The answer has no time zone."
  ([id] (datetime id nil))
  ([id opts] (input :datetime id opts)))

(defn dialog
  "Show children in a dialog when :is-open is true. Set :side for a drawer."
  ([id title children] (dialog id title children nil))
  ([id title children opts]
   (component :dialog id (merge (defaults :dialog :is-open) (schema/options opts))
              {:label (str title) :children (some-> children vec)})))

(defn diff
  "Show a unified diff. Use :children for controls or :previews for changed media."
  ([id patch] (diff id patch nil))
  ([id patch opts] (component :diff id opts {:patch (str patch)})))

(defn divider
  "Show a horizontal rule."
  ([id] (divider id nil))
  ([id opts] (component :divider id opts nil)))

(defn each
  "Repeat children for each item in an expression's list. Give an item key path, optional opts, then children.
  Use :sort {:state state-path :keys {key {:path item-path :kind :text}}} for local sorting.
  Use string sort keys. The kind can be :text (the default) or :number.
  Set :is-reorderable to send reorder events. The items expression must be a literal list."
  [id items key & children]
  (let [[opts children] (options-and-nodes children)]
    (assoc (component :each id opts {:key key :children (vec children)}) :items items)))

(defn flex
  "Lay out children in a row or column."
  ([id children] (flex id children nil))
  ([id children opts]
   (component :flex id (merge (defaults :flex :direction) (schema/options opts))
              {:children (some-> children vec)})))

(defn grid
  "Lay out children in equal columns."
  ([id children] (grid id children nil))
  ([id children opts] (component :grid id opts {:children (some-> children vec)})))

(defn heading
  "Show a heading. Use :level to set its level from 1 to 6."
  ([id text] (heading id text nil))
  ([id text opts]
   (component :heading id (merge (defaults :heading :level) (schema/options opts)) {:text (str text)})))

(defn picture
  "Read picture fields from bytes or a file path for use in a view."
  ([value] (picture value nil))
  ([value opts] (source/fields "picture" value nil (:media-type (schema/options opts)))))

(defn image
  "Show a picture with alt text. Set :before to compare with the old picture."
  ([id value alt] (image id value alt nil))
  ([id value alt opts]
   (source/check-alt! alt :image)
   (let [{:keys [before media-type] :as opts} (schema/options opts)]
     (component :image id (dissoc opts :before :media-type)
                (cond-> (assoc (picture value {:media-type media-type}) :alt alt)
                  (some? before) (assoc :before
                                        (if (map? before)
                                          (source/request "picture" {"picture" (update-keys before #(str/replace (name %) "-" "_"))})
                                          (picture before))))))))

(defn link
  "Show links. Give each link an ID, label and target."
  ([id links] (link id links nil))
  ([id links opts] (component :link id opts {:links (some-> links vec)})))

(defn listing
  "Show a list of items. Set :is-ordered for a numbered list."
  ([id items] (listing id items nil))
  ([id items opts]
   (component :list id (merge (defaults :list :is-ordered) (schema/options opts)) {:items (some-> items vec)})))

(defn media
  "Play audio or video from bytes, a path or a URL. Give alt text and set :kind if needed."
  ([id value alt] (media id value alt nil))
  ([id value alt opts]
   (source/check-alt! alt :media)
   (let [{:keys [before kind media-type] :as opts} (schema/options opts)
         fields (source/fields "media" value kind media-type)]
     (component :media id (dissoc opts :before :kind :media-type)
                (cond-> (assoc fields :alt alt)
                  (some? before) (assoc :before (dissoc (source/fields "media" before (:kind fields) nil) :kind)))))))

(defn menu
  "Show a menu of buttons, submenus and dividers."
  ([id label children] (menu id label children nil))
  ([id label children opts] (component :menu id opts {:label (str label) :children (some-> children vec)})))

(defn multiline
  "Add a text field that keeps line breaks."
  ([id] (multiline id nil))
  ([id opts] (input :multiline id opts)))

(defn otp
  "Add a one-time code field. A nonblank answer is a secret handle."
  ([id] (otp id nil))
  ([id opts] (input :otp id opts)))

(defn output
  "Show durable log output. Set :default-expanded to open it at first."
  ([id] (output id nil))
  ([id opts] (component :log id opts nil)))

(defn paragraph
  "Show Markdown text."
  ([id text] (paragraph id text nil))
  ([id text opts] (component :paragraph id opts {:text (str text)})))

(defn password
  "Add a masked field. A nonblank answer is a secret handle."
  ([id] (password id nil))
  ([id opts] (input :password id opts)))

(defn plaintext
  "Add a single-line text field."
  ([id] (plaintext id nil))
  ([id opts] (input :plaintext id opts)))

(defn progress
  "Show progress. Give :value from 0 to 1, or :done and :total."
  ([id] (progress id nil))
  ([id opts] (component :progress id opts nil)))

(defn scene
  "Show a 3D scene. Give its width and height, and add :objects or :meshes."
  ([id width height] (scene id width height nil))
  ([id width height opts]
   (let [{:keys [objects meshes] :as opts} (schema/options opts)]
     (component :scene id opts {:width width :height height :objects (vec objects) :meshes (vec meshes)}))))

(defn section
  "Group children under a label. Give an options map before the children to set node options."
  [id title & children]
  (let [[opts children] (options-and-nodes children)]
    (component :section id opts {:label (str title) :children (vec children)})))

(defn select
  "Add a field with one or more options. Set :display to radio for visible choices."
  ([id choices] (select id choices nil))
  ([id choices opts] (input :select id (assoc (schema/options opts) :options (some-> choices vec)))))

(defn skeleton
  "Show a loading placeholder. Set :lines or use the block :variant."
  ([id] (skeleton id nil))
  ([id opts] (component :skeleton id (merge {:lines 3 :variant "text"} (schema/options opts)) nil)))

(defn slider
  "Add a slider. Set :min, :max and :step to change its range."
  ([id] (slider id nil))
  ([id opts] (input :range id opts)))

(defn spinner
  "Show a work indicator. Only live views animate it."
  ([id] (spinner id nil))
  ([id opts] (component :spinner id (merge (defaults :spinner :is-active :text :variant) (schema/options opts)) nil)))

(defn status
  "Show one status line. Add :tone, :detail or :label in opts."
  ([id text] (status id text nil))
  ([id text opts] (component :status id opts {:text text})))

(defn steps
  "Show a list of steps. Give each step an ID and label."
  ([id items] (steps id items nil))
  ([id items opts] (component :steps id opts {:steps (some-> items vec)})))

(defn table
  "Show a table with columns, and optional :rows or :groups.
  Set :is-sortable to sort by a column header, or :is-reorderable to send row reorder events."
  ([id columns] (table id columns nil))
  ([id columns opts] (component :table id opts {:columns (some-> columns vec)})))

(defn tabs
  "Show one child at a time. Give optional opts before the children. Use :state for the active tab path."
  [id & children]
  (let [[opts children] (options-and-nodes children)]
    (component :tabs id opts {:children (vec children)})))

(defn tally
  "Show labelled counts as shares of one bar."
  ([id segments] (tally id segments nil))
  ([id segments opts] (component :tally id opts {:segments (some-> segments vec)})))

(defn thread
  "Show a conversation with a text input."
  ([id messages] (thread id messages nil))
  ([id messages opts]
   (component :thread id (merge {:messages []} (schema/options opts))
              (when messages {:messages (vec messages)}))))

(defn timeline
  "Show labelled time spans. Start and end are in epoch milliseconds."
  ([id lanes] (timeline id lanes nil))
  ([id lanes opts]
   (let [defaults (schema/known-fields (schema/item-fields :lane) :tone)]
     (component :timeline id opts {:lanes (when lanes (mapv #(merge defaults (schema/options %)) lanes))}))))

(defn toggle
  "Add a choice with text options or option maps."
  ([id choices] (toggle id choices nil))
  ([id choices opts]
   (input :toggle id (merge (defaults :toggle :is-multiple) (schema/options opts)
                            {:options (mapv #(if (string? %) {:value % :label %} %) choices)}))))
