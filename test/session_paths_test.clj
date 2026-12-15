(ns session-paths-test
  (:require [clojure.java.io :as io]
            [lazytest.core :refer [defdescribe expect it]]
            [vis.internal.session-paths :as paths]))

(defdescribe home-expansion
  (it "expands a leading tilde and leaves every other path alone"
      (binding [paths/*home* "/home/ada"]
        (expect (= "/home/ada" (paths/expand "~")))
        (expect (= "/home/ada/notes.md" (paths/expand "~/notes.md")))
        (expect (= "/home/ada/" (paths/expand "~/")))
        (expect (= "~ada/notes.md" (paths/expand "~ada/notes.md")))
        (expect (= "/srv/~/notes.md" (paths/expand "/srv/~/notes.md")))
        (expect (= "notes.md" (paths/expand "notes.md")))
        (expect (nil? (paths/expand nil)))
        (expect (= "/home/ada/notes.md"
                   (.getPath ^java.io.File (paths/expand (io/file "~/notes.md")))))
        (expect (= "notes.md" (.getPath ^java.io.File (paths/expand (io/file "notes.md")))))
        (expect (= "/home/ada/notes.md" (str (paths/expand (.toPath (io/file "~/notes.md"))))))))

  (it "reads the home directory from the environment"
      ;; Babashka keeps the home of the machine that built it in user.home.
      (expect (= (or (System/getenv "HOME") (System/getenv "USERPROFILE")
                     (System/getProperty "user.home"))
                 (paths/home)))))
