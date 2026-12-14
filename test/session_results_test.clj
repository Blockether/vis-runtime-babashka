(ns session-results-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [session-results :as results]))

(def report
  {"language" "python" "total" 128 "passed" 128 "failed" 0 "skipped" 0
   "duration_ms" 1842 "failures" [] "output" "128 passed in 1.84s" "is_passed" true})

(def failed-report
  {"language" "python" "total" 128 "passed" 126 "failed" 2 "skipped" 0
   "duration_ms" 1842 "is_passed" false
   "failures" [{"test" "test_create_user" "path" "tests/users.py" "line" 42
                "message" "Expected 201, got 500"}
               {"test" "test_delete_user" "path" "tests/users.py" "line" 87
                "message" "Expected 204, got 403"}]})

(def repeated
  {"path" "src/users.py" "line" 12 "column" 1 "level" "error" "rule" "F401"
   "message" "os imported but unused" "count" 3
   "also" [{"position" 1 "path" "src/api.py" "line" 8 "column" 1}
           {"position" 2 "path" "src/auth.py" "line" 24 "column" 1}]})

(def lint-report
  {"language" "python" "files" 41 "errors" 3 "warnings" 0 "is_clean" false
   "diagnostics" [repeated]})

(defn- printed [value] (pr-str value))

(defdescribe compact-text
  (it "counts a passing run and its time"
      (expect (= "128 passed · 1.84s" (results/text "run_tests" report)))
      (expect (= "126 passed · 2 failed · 1.84s\n  tests/users.py:42 test_create_user: Expected 201, got 500\n  tests/users.py:87 test_delete_user: Expected 204, got 403"
                 (results/text "run_tests" failed-report))))

  (it "names skipped tests, short times and coverage"
      (expect (= "3 passed · 1 skipped · 460ms"
                 (results/text "run_tests" {"passed" 3 "failed" 0 "skipped" 1 "duration_ms" 460 "failures" []})))
      (expect (= "3 passed · coverage 82.5% (240/291 lines) · 460ms"
                 (results/text "run_tests" {"passed" 3 "failed" 0 "duration_ms" 460 "failures" []
                                            "coverage" {"unit" "lines" "covered" 240 "total" 291}})))
      (expect (= "0 tests" (results/text "run_tests" {"passed" 0 "failed" 0 "skipped" 0 "total" 0 "failures" []}))))

  (it "keeps one line per finding and every place of a repeat"
      (expect (= (str "3 errors · 41 files\n"
                      "error F401 os imported but unused ×3\n"
                      "  src/users.py:12:1\n"
                      "  src/api.py:8:1\n"
                      "  src/auth.py:24:1")
                 (results/text "lint_code" lint-report))))

  (it "counts the levels of a syntax check"
      (expect (= "12 files · clean"
                 (results/text "check_syntax" {"files" 12 "is_clean" true "diagnostics" []})))
      (expect (= "1 error · 1 warning · 2 files\nwarning unused\n  a.py:3:5\nerror bad\n  b.py:1"
                 (results/text "check_syntax"
                               {"files" 2 "is_clean" false
                                "diagnostics" [{"path" "a.py" "line" 3 "column" 5 "level" "warning"
                                                "message" "unused"}
                                               {"path" "b.py" "line" 1 "column" 0 "level" "error"
                                                "message" "bad"}]}))))

  (it "counts a format run"
      (expect (= "3 changed · 38 unchanged · +12 -4"
                 (results/text "format_code" {"changed" ["a" "b" "c"]
                                              "unchanged" (vec (map #(str "f" %) (range 38)))
                                              "lines_added" 12 "lines_removed" 4})))
      (expect (= "no changes · 38 unchanged"
                 (results/text "format_code" {"changed" []
                                              "unchanged" (vec (map #(str "f" %) (range 38)))}))))

  (it "leaves other tools and other values alone"
      (expect (nil? (results/text "grep" {"matches" 2})))
      (expect (nil? (results/text "run_tests" "128 passed")))
      (expect (nil? (results/text "run_tests" {"unknown" true})))
      (expect (= {"matches" 2} (results/hint "grep" {"matches" 2})))))

(defdescribe print
  (it "prints a report short, a list of reports by its first line"
      (expect (= "128 passed · 1.84s" (printed (results/hint "run_tests" report))))
      (expect (= "128 passed · 1.84s" (str (results/hint "run_tests" report))))
      (expect (= "[128 passed · 1.84s 3 errors · 41 files]"
                 (printed [(results/hint "run_tests" report) (results/hint "lint_code" lint-report)])))
      (expect (= (str "128 passed · 1.84s\n"
                      "3 errors · 41 files\n"
                      "error F401 os imported but unused ×3\n"
                      "  src/users.py:12:1\n"
                      "  src/api.py:8:1\n"
                      "  src/auth.py:24:1\n")
                 (with-out-str (println (results/hint "run_tests" report))
                               (println (results/hint "lint_code" lint-report))))))

  (it "prints a value without a hint in the usual shape"
      (expect (= "{\"passed\" 128}" (printed {"passed" 128})))
      (expect (= (str "{passed 128}" (System/lineSeparator))
                 (with-out-str (println {"passed" 128}))))
      (expect (= "{:passed 128}" (printed {:passed 128})))
      (expect (= "{\"passed\" 128}"
                 (printed (with-meta {"passed" 128} {:other true})))))

  (it "prints the data when a hinted map changed"
      (let [report (results/hint "run_tests" report)]
        (expect (= (printed (assoc (with-meta report nil) "passed" 1))
                   (printed (assoc report "passed" 1)))))))

(defdescribe data
  (it "keeps every key of the result"
      (let [report (results/hint "run_tests" report)]
        (expect (= 128 (get report "passed")))
        (expect (= 128 (first (keep #(when (= "passed" (key %)) (val %)) report))))
        (expect (= (count report) 9))
        (expect (= report {"language" "python" "total" 128 "passed" 128 "failed" 0 "skipped" 0
                           "duration_ms" 1842 "failures" [] "output" "128 passed in 1.84s"
                           "is_passed" true}))
        (expect (= "tests/users.py" (get-in (results/hint "run_tests" failed-report)
                                            ["failures" 0 "path"])))))

  (it "keeps the JSON form and the round trip of a result"
      (doseq [tool ["run_tests" "lint_code"]]
        (let [value (if (= tool "run_tests") failed-report lint-report)
              hinted (results/hint tool value)]
          (expect (= (json/generate-string value) (json/generate-string hinted)))
          (expect (= (json/parse-string (json/generate-string hinted)) value))))))
