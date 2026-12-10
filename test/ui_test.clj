(ns ui-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [vis.internal.context :as context]
            [vis.internal.wire :as wire]
            [vis.ui :as ui]
            [vis.ui.app]
            [vis.ui.canvas :as canvas]
            [vis.ui.diff]
            [vis.ui.limit]
            [vis.ui.picture :as picture]
            [vis.ui.scene]
            [vis.ui.select]
            [vis.ui.table]
            [vis.ui.toggle]))

(defdescribe media-context
  (it "builds nodes locally and sends media fields to the bound host"
      (let [requests (atom [])
            node (ui/paragraph "p" "Text")
            missing (try (picture/type [1 2])
                         (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))
            probe (binding [context/*context*
                            {::context/invoke
                             (fn [service [op payload]]
                               (swap! requests conj [service op (update payload "data" vec)])
                               {"media_type" "image/png"})}]
                    (picture/type [1 2]))]
        (expect (= {:id "p" :type "paragraph" :text "Text"} node))
        (expect (= "unavailable" missing))
        (expect (= "image/png" probe))
        (expect (= [[:ui-media "picture" {"data" [1 2] "type_only" true}]] @requests))
        (when-let [path (System/getenv "VIS_UI_TEST_VIEW")]
          (spit path (json/generate-string node) :encoding "UTF-8")))))

(def ^:private expected-builders
  '{vis.ui #{app avatar badge button canvas card chart checkbox code collapsible compare datetime
             dialog diff divider each flex grid heading image link listing media menu multiline node otp
             output paragraph password picture plaintext progress scene section select skeleton slider
             spinner status steps table tabs tally thread timeline toggle}
    vis.ui.app #{shortcut}
    vis.ui.canvas #{card edge frame note picture shape text}
    vis.ui.diff #{preview}
    vis.ui.limit #{bound fit}
    vis.ui.picture #{type}
    vis.ui.scene #{mesh object}
    vis.ui.select #{option}
    vis.ui.table #{column group row}
    vis.ui.toggle #{option}})

(def ^:private host-app-verbs '#{state events changed patch close})


(defdescribe builder-catalog
  (it "defines the builders with docs and arities, but no live app verbs"
      (let [actual
            (into {} (for [n (all-ns) :let [name (str (ns-name n))]
                             :when (clojure.string/starts-with? name "vis.ui")]
                         [(ns-name n)
                          (into {} (keep (fn [[sym v]]
                              (when (:arglists (meta v)) [sym (select-keys (meta v) [:doc :arglists])]))
                            (ns-publics n)))]))]
        (expect (= expected-builders (update-vals actual (comp set keys))))
        (expect (not-any? (get actual 'vis.ui) host-app-verbs))
        (doseq [definitions (vals actual)
                {:keys [doc arglists]} (vals definitions)]
          (expect (and (string? doc) (not (str/blank? doc))))
          (expect (every? vector? arglists))))))

(defdescribe
  builder-results
  (it
    "uses schema defaults, preserves options and builds canvas edges"
    (expect
      (=
        [{:type "heading" :id "n1" :text "Text" :level 2 :is-growing true}
         {:type "toggle" :name "choice" :options [{:value "yes" :label "yes"}] :is-multiple false}
         {:id "card" :title "Note" :kind "note" :edges [{:from "n1" :label "Last"}]} 200]
        [(vis.ui/heading "n1" "Text" {:is_growing true})
                   (vis.ui/toggle "choice" ["yes"])
                   (vis.ui.canvas/note "card" "Note" {:after ["n1" {:from "n1" :label "Last"}]})
                   (vis.ui.limit/bound :diff :threads)]))))

(defdescribe
  assembled-app-and-scene
  (it
    "puts app headers before the body and fills scene collections"
    (expect
      (=
        [{:placement "attachment"
          :title "Console"
          :description "2"
          :nodes [{:type "plaintext" :name "search" :id "search"}
                  {:type "paragraph" :id "body" :text "Text"}]
          :header ["search"]}
         {:type "scene" :id "world" :width 80 :height 40 :objects [] :meshes []}
         {:type "scene" :id "world" :width 80 :height 40 :objects [{:id "ball"}] :meshes []}]
        [(vis.ui/app "Console" {:description 2 :header [{:type "plaintext" :name "search"}]}
                         {:type "paragraph" :id "body" :text "Text"})
                       (vis.ui/scene "world" 80 40)
                       (vis.ui/scene "world" 80 40 {:objects '({:id "ball"}) :meshes nil})]))))


(defdescribe live-view-options
  (it "keeps section options apart from its children"
      (let [child (ui/paragraph "p" "Text" {:bind {:text {"$state" "/name"}}})]
        (expect (= {:id "s" :type "section" :label "Section" :when false :hint "Hide"
                    :children [child]}
                   (ui/section "s" "Section" {:when false :hint "Hide"} child)))))
  (it "keeps a null each expression"
      (expect (= {:id "rows" :type "each" :items nil :key "/id" :children []}
                 (ui/each "rows" nil "/id"))))
  (it "keeps each and table sort and reorder options on the wire"
      (let [items {"$lit" [{"id" "a" "score" 7}]}
            sort-config {:state "/order" :keys {"by-score" {:path "/score" :kind :number}}}
            each-node (ui/each "rows" items "/id" {:sort sort-config :is_reorderable true})
            table (ui/table "scores" [{:id "score" :label "Score"}]
                            {:is-sortable true :is-reorderable true})]
        (expect (= {"id" "rows" "type" "each" "items" items "key" "/id" "children" []
                    "sort" {"state" "/order" "keys" {"by-score" {"path" "/score" "kind" "number"}}}
                    "is_reorderable" true}
                   (wire/value each-node)))
        (expect (= {"id" "scores" "type" "table" "columns" [{"id" "score" "label" "Score"}]
                    "is_sortable" true "is_reorderable" true}
                   (wire/value table))))))

(defdescribe skeleton-options
  (it "uses default lines and variant and keeps an explicit null condition"
      (expect (= {:id "loading" :type "skeleton" :lines 3 :variant "text"}
                 (ui/skeleton "loading")))
      (expect (= {:id "loading" :type "skeleton" :lines 2 :variant :block :when nil}
                 (ui/skeleton "loading" {:lines 2 :variant :block :when nil})))))

(defdescribe canvas-arrow-contract
  (it "uses the shared arrow fields and typed errors"
      (doseq [{:strs [name request] expected "expect"}
              (json/parse-string (slurp "test/fixtures/ui-arrows.json"))]
        (let [reply (try
                      {"value" (some->> (:edges (canvas/card "card" "Title" request))
                                         (mapv #(update-keys % clojure.core/name)))}
                      (catch Exception e
                        {"error" {"type" (get (ex-data e) :media-error "ValueError")
                                  "message" (ex-message e)}}))]
          (if-let [prefix (get-in expected ["error" "message_prefix"])]
            (expect (and (= (get-in expected ["error" "type"]) (get-in reply ["error" "type"]))
                         (str/starts-with? (get-in reply ["error" "message"] "") prefix)) name)
            (expect (= expected reply) name))))))
