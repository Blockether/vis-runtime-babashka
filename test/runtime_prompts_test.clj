(ns runtime-prompts-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [session-state :as state]))

(defn- descriptor []
  (let [root (or (System/getenv "VIS_BB_TEST_PACKAGE") ".")]
    (json/parse-string-strict (slurp (fs/file root "vis-runtime.json")) true)))

(defdescribe runtime-prompts
  (it "states the checkpoint codec that the peer advertises"
      (let [descriptor (descriptor)
            stored (get-in descriptor [:session :state])]
        (expect (= "vis-babashka-data" (get state/codec "id")))
        (expect (= (get state/codec "id") (get stored :format_id)))
        (expect (= (get state/codec "version") (get stored :format_version)))
        (expect (re-matches #"\d+\.\d+\.\d+" (get descriptor :version)))))

  (it "names the preferred tools and the discovery verbs in a short core prompt"
      (let [core (get-in (descriptor) [:session :prompts :core])]
        (expect (every? #(str/includes? core %)
                        ["@(show " "@(grep " "@(ls " "@(edit " "@(fold-session " "@(apropos " "@(doc " "(gather (show "]))
        (expect (< (count core) 2400))))

  (it "uses only facts that the gateway gives"
      (let [{:keys [core capabilities]} (get-in (descriptor) [:session :prompts])
            shell (get-in (descriptor) [:session :presentation :guides :shell])
            facts (into #{} (mapcat #(map second (re-seq #"\{\{[#^/]?([a-z_]+)\}\}" %))) [core capabilities shell])]
        (expect (str/includes? core "{{#shell_on}}"))
        (expect (every? #{"shell" "shell_on" "session_root" "languages"} facts))))

  (it "gives line filters that run without a require"
      (let [{:keys [prompts presentation]} (:session (descriptor))
            shell (get-in presentation [:guides :shell])
            run (fn [setup code]
                  (binding [*ns* (create-ns 'prompt-example)]
                    (refer-clojure)
                    (eval setup)
                    (str/split-lines (with-out-str (eval (read-string code))))))
            from (fn [text start] (subs text (str/index-of text start)))]
        (expect (= ["one" "two"]
                   (run '(def r {:exit 0 :stdout "one\ntwo\n"})
                     (from (:core prompts) "(run! println (take-last"))))
        (expect (= ["an error"]
                   (run '(def p (delay {:stdout "fine\nan error\nfine"}))
                     (from shell "(run! println (filter"))))))

  (it "names a bound verb in every guide"
      (let [guides (get-in (descriptor) [:session :presentation :guides])
            project (:project guides)
            fields (concat (vals (dissoc guides :project)) (vals project))
            text (fn [key] (get guides key))]
        (expect (= "/" (:separator project)))
        (expect (str/includes? (:example project) "@({name} "))
        (expect (str/includes? (:usage project) "(gather "))
        (expect (<= 4 (count guides) 9))
        (expect (every? #(<= 1 (count %) 4096) fields))
        (expect (every? #(not (str/includes? % "fold-session")) fields))
        (expect (str/includes? (text :shell) "(gather a b)"))
        (expect (every? #(not (re-find #"vis/[a-z]+_[a-z]" %)) fields))
        (expect (str/includes? (text :history) "(read-session "))
        (expect (str/includes? (text :history) ":view \"blocks\""))
        (expect (str/includes? (text :council_lead) "(council/run "))
        (expect (str/includes? (text :council_lead) "(task/wait "))
        (expect (str/includes? (text :council_child) "(get-in vis/ctx"))
        (expect (str/includes? (text :council_child) "(council/ask "))
        (expect (str/includes? (text :council_messages) "@(council/publish ")))))
