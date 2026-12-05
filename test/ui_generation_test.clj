(ns ui-generation-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [lazytest.core :refer [around-each defdescribe expect it set-ns-context!]])
  (:import [java.lang ProcessHandle]
           [java.util Arrays]))

(def ^:dynamic *scratch* nil)

(set-ns-context!
 [(around-each [run]
               (binding [*scratch* (fs/create-temp-dir {:prefix "vis-bb-ui-test-"})]
                 (try (run)
                      (finally (fs/delete-tree *scratch*)))))])

(defn- bb! [& args]
  (let [exe (-> (ProcessHandle/current) .info .command (.orElseThrow))]
    @(process/process (into [exe] args)
                      {:dir (str *scratch*) :out :string :err :string
                       :extra-env {"BABASHKA_CLASSPATH" ""}})))

(defn- run-form! [form]
  (let [{:keys [exit out err]} (bb! "-e" (pr-str form))]
    (when-not (= 0 exit) (throw (ex-info err {:exit exit})))
    (edn/read-string out)))

(defn- stage-generator! []
  (fs/copy-tree "fixtures/vis" (fs/path *scratch* "fixtures/vis"))
  (fs/copy-tree "src/ui" (fs/path *scratch* "src/ui"))
  (doseq [path ["UPSTREAM" "generate_ui.clj"]]
    (fs/copy path (fs/path *scratch* path))))

(defn- generate! [] (bb! "--classpath" "src" "generate_ui.clj"))

(defdescribe regeneration
  (it "regenerates both files byte for byte without a Vis checkout"
      (stage-generator!)
      (let [{:keys [exit err]} (generate!)]
        (when-not (= 0 exit) (throw (ex-info err {:exit exit}))))
      (doseq [path ["generated/extension_ui.bb" "generated/session_ui.bb"]]
        (expect (Arrays/equals (fs/read-all-bytes path) (fs/read-all-bytes (fs/path *scratch* path))))))

  (it "rejects a schema that does not match the recorded digest"
      (stage-generator!)
      (spit (fs/file *scratch* "fixtures/vis/view.json") " " :append true)
      (let [{:keys [exit err]} (generate!)]
        (expect (not= 0 exit))
        (expect (str/includes? err "The view schema copy does not match the Vis pin."))))

  (it "rejects a new upstream pin with an old schema copy"
      (stage-generator!)
      (spit (fs/file *scratch* "UPSTREAM") (apply str (repeat 40 "0")))
      (let [{:keys [exit err]} (generate!)]
        (expect (not= 0 exit))
        (expect (str/includes? err "The view schema copy does not match the Vis pin.")))))

(defn- public-views [asset]
  (run-form!
   `(do
      (load-file ~asset)
      (prn (into (sorted-map)
                 (for [n# (all-ns)
                       :let [space# (str (ns-name n#))]
                       :when (or (= "vis.ui" space#) (str/starts-with? space# "vis.ui."))
                       [member# v#] (ns-publics n#)]
                   [(str space# "/" member#) (:arglists (meta v#))]))))))

(defdescribe session-ui
  (it "keeps the names and arities of the legacy session SDK"
      (let [legacy (slurp "generated/extension_ui.bb" :encoding "UTF-8")
            ui-start (str/index-of legacy "(ns\n vis.ui\n")
            old-path (str (fs/path *scratch* "legacy-ui.bb"))
            ;; The gateway loaded this shared UI body after the base SDK. The first
            ;; three lines in extension_ui.bb are only for extension workers.
            _ (spit old-path (str (slurp "src/vis.clj" :encoding "UTF-8") "\n" (subs legacy ui-start)))
            old (public-views old-path)
            new (public-views (str (fs/absolutize "generated/session_ui.bb")))]
        (expect (contains? old "vis.ui/picture"))
        (expect (contains? old "vis.ui.limit/bound"))
        (expect (= old new))))

  (it "builds nodes locally and sends media fields through the active block function"
      (let [result (run-form!
                    `(do (load-file ~(str (fs/absolutize "generated/session_ui.bb")))
                         (let [requests# (atom [])
                               node# (~'vis.ui/paragraph "p" "Text")
                               missing# (try (~'vis.ui.picture/type [1 2])
                                             (catch clojure.lang.ExceptionInfo e# (:code (ex-data e#))))
                               probe# (binding [~'session-ui-port/*request-media*
                                                (fn [op# payload#]
                                                  (swap! requests# conj [op# (update payload# "data" vec)])
                                                  {"media_type" "image/png"})]
                                        (~'vis.ui.picture/type [1 2]))]
                           (prn [node# missing# probe# @requests# (find-ns '~'vis.extension)]))))]
        (expect (= [{:id "p" :type "paragraph" :text "Text"} "unavailable" "image/png"
                    [["picture" {"data" [1 2] "type_only" true}]] nil]
                   result))
        (when-let [path (System/getenv "VIS_UI_TEST_VIEW")]
          (spit path (json/generate-string (first result)) :encoding "UTF-8"))))

  (it "uses the runtime names for built-ins and extension bindings"
      (expect (= ["vis/mcp!" "vis/next-page" "vis.ui/state" "tools-for/is_ready" "owner/find_file"]
                 (run-form!
                  `(do (load-file ~(str (fs/absolutize "generated/session_ui.bb")))
                       (prn [(~'session-ui-naming/builtin-name "mcp_bind")
                             (~'session-ui-naming/builtin-name "next_page")
                             (~'session-ui-naming/builtin-name "ui.state")
                             (~'session-ui-naming/extension-name '~'tools-for/ready? "is_tools_for_ready" nil nil)
                             (~'session-ui-naming/extension-name '~'find-file "first_lib_find_file" '~'first-lib/find-file "owner")])))))))

(def ^:private expected-builders
  '{vis.ui #{app badge board button canvas card chart checkbox code collapsible compare datetime
             dialog diff divider flex grid heading image link listing media menu multiline node otp
             output paragraph password picture plaintext progress scene section select slider
             spinner stat status steps table tally thread timeline toggle}
    vis.ui.app #{shortcut}
    vis.ui.board #{column epic issue person}
    vis.ui.canvas #{card edge frame note picture shape text}
    vis.ui.diff #{preview}
    vis.ui.limit #{bound fit}
    vis.ui.picture #{type}
    vis.ui.scene #{mesh object}
    vis.ui.select #{option}
    vis.ui.table #{column group row}
    vis.ui.toggle #{option}})

(def ^:private host-app-verbs '#{state events changed patch close})


(defn- run-ui! [source]
  (run-form! (list 'do
                  (list 'load-file (str (fs/absolutize "generated/session_ui.bb")))
                  (list 'prn (binding [*read-eval* false] (read-string source))))))

(defdescribe generated-builder-catalog
  (it "defines the builders with docs and arities, but no live app verbs"
      (let [actual
            (run-ui!
             "(into {} (for [n (all-ns) :let [name (str (ns-name n))]
                             :when (clojure.string/starts-with? name \"vis.ui\")]
                         [(ns-name n)
                          (into {} (keep (fn [[sym v]]
                              (when (:arglists (meta v)) [sym (select-keys (meta v) [:doc :arglists])]))
                            (ns-publics n)))]))")]
        (expect (= expected-builders (update-vals actual (comp set keys))))
        (expect (not-any? (get actual 'vis.ui) host-app-verbs))
        (doseq [definitions (vals actual)
                {:keys [doc arglists]} (vals definitions)]
          (expect (and (string? doc) (not (str/blank? doc))))
          (expect (every? vector? arglists))))))

(defdescribe
  generated-builder-results
  (it
    "uses schema defaults, preserves options and builds canvas edges"
    (expect
      (=
        [{:type "heading" :id "n1" :text "Text" :level 2 :is-growing true}
         {:type "toggle" :name "choice" :options [{:value "yes" :label "yes"}] :is-multiple false}
         {:id "card" :title "Note" :kind "note" :edges [{:from "n1" :label "Last"}]} 200]
        (run-ui!
          "[(vis.ui/heading \"n1\" \"Text\" {:is_growing true})
                   (vis.ui/toggle \"choice\" [\"yes\"])
                   (vis.ui.canvas/note \"card\" \"Note\" {:after [\"n1\" {:from \"n1\" :label \"Last\"}]})
                   (vis.ui.limit/bound :diff :threads)]")))))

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
        (run-ui!
          "[(vis.ui/app \"Console\" {:description 2 :header [{:type \"plaintext\" :name \"search\"}]}
                         {:type \"paragraph\" :id \"body\" :text \"Text\"})
                       (vis.ui/scene \"world\" 80 40)
                       (vis.ui/scene \"world\" 80 40 {:objects '({:id \"ball\"}) :meshes nil})]")))))


(defdescribe canvas-arrow-contract
  (it "uses the shared arrow fields and typed errors"
      (doseq [{:strs [name request] expected "expect"}
              (json/parse-string (slurp "test/fixtures/ui-arrows.json"))]
        (let [reply (run-ui! (str "(try {\"value\" (some->> (:edges (vis.ui.canvas/card \"card\" \"Title\" "
                                  (pr-str request)
                                  ")) (mapv #(update-keys % clojure.core/name)))} "
                                  "(catch Exception e {\"error\" {\"type\" (get (ex-data e) :media-error \"ValueError\") "
                                  "\"message\" (ex-message e)}}))"))]
          (if-let [prefix (get-in expected ["error" "message_prefix"])]
            (expect (and (= (get-in expected ["error" "type"]) (get-in reply ["error" "type"]))
                         (str/starts-with? (get-in reply ["error" "message"] "") prefix)) name)
            (expect (= expected reply) name))))))
