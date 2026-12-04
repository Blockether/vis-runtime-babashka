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
