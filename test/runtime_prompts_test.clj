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

  (it "keeps fold advice out of the core prompt and names the discovery verbs"
      (let [core (get-in (descriptor) [:session :prompts :core])]
        (expect (not (str/includes? core "fold")))
        (expect (str/includes? core "(apropos "))
        (expect (str/includes? core "(doc "))
        (expect (str/includes? core "(vis/defs)"))
        (expect (str/includes? core "(show "))
        (expect (str/includes? core "(grep "))
        (expect (str/includes? core "in a `def`. Print only the lines"))
        (expect (not (str/includes? core "(read-session ")))
        (expect (str/includes? core "checkpoint"))
        (expect (str/includes? core "vis/roots"))
        (expect (not (str/includes? core "(vis/roots)")))))

  (it "gives the capabilities text a runnable parallel call and known Mustache facts"
      (let [capabilities (get-in (descriptor) [:session :prompts :capabilities])
            facts (into #{} (map second (re-seq #"\{\{[#^/]?([a-z_]+)\}\}" capabilities)))]
        (expect (str/includes? capabilities "(gather "))
        (expect (str/includes? capabilities "{{#shell_on}}"))
        (expect (every? #{"shell" "shell_setting" "shell_on" "windows"} facts))))

  (it "gives line filters that run without a require"
      (let [prompts (get-in (descriptor) [:session :prompts])
            recipe (fn [part start]
                     (first (filter #(str/starts-with? % start)
                                    (take-nth 2 (rest (str/split (get prompts part) #"`"))))))
            run (fn [setup code]
                  (binding [*ns* (create-ns 'prompt-example)]
                    (refer-clojure)
                    (eval setup)
                    (str/split-lines (with-out-str (eval (read-string code))))))]
        (expect (= ["a hit" "b hit"]
                   (run '(def hits "a hit\na test hit\nb hit")
                     (recipe :core "(run! println"))))
        (expect (= ["an error"]
                   (run '(def p (delay {:stdout "fine\nan error\nfine"}))
                     (recipe :capabilities "(run! println"))))))

  (it "names a bound verb in every guide"
      (let [guides (get-in (descriptor) [:session :presentation :guides])
            project (:project guides)
            fields (concat (vals (dissoc guides :project)) (vals project))
            text (fn [key] (get guides key))]
        (expect (= "/" (:separator project)))
        (expect (str/includes? (:example project) "@({name} "))
        (expect (str/includes? (:usage project) "(gather "))
        (expect (<= 4 (count guides) 8))
        (expect (every? #(<= 1 (count %) 4096) fields))
        (expect (every? #(not (str/includes? % "fold-session")) fields))
        (expect (every? #(not (re-find #"vis/[a-z]+_[a-z]" %)) fields))
        (expect (str/includes? (text :history) "(read-session "))
        (expect (str/includes? (text :history) ":view \"blocks\""))
        (expect (str/includes? (text :council_lead) "(council/run "))
        (expect (str/includes? (text :council_lead) "(task/wait "))
        (expect (str/includes? (text :council_child) "(get-in vis/ctx"))
        (expect (str/includes? (text :council_child) "(council/ask "))
        (expect (str/includes? (text :council_messages) "@(council/publish ")))))
