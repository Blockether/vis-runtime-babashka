(ns session-results-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [session-results :as results]
            [vis.internal.session-process :as processes]))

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

(defdescribe report-printing
  (it "prints a report short, a list of reports by its first line"
      (expect (= "128 passed · 1.84s" (printed (results/hint "run_tests" report))))
      (expect (= "128 passed · 1.84s" (str (results/hint "run_tests" report))))
      (expect (= "[128 passed · 1.84s 3 errors · 41 files]"
                 (printed [(results/hint "run_tests" report) (results/hint "lint_code" lint-report)])))
      (expect (= (str "128 passed · 1.84s" (System/lineSeparator)
                      "3 errors · 41 files\n"
                      "error F401 os imported but unused ×3\n"
                      "  src/users.py:12:1\n"
                      "  src/api.py:8:1\n"
                      "  src/auth.py:24:1" (System/lineSeparator))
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

(def hits
  [{"name" "py.run_tests" "kind" "tool" "body" "Run tests"}])

(def members
  [{"session_id" "abc" "title" "Build" "state" "running"}])

(def attachments
  [{"id" "a1" "filename" "demo.txt" "size" 12 "media_type" "text/plain"}])

(def repl-eval
  {"value" "4950" "output" "" "error" "" "duration_ms" 3 "is_running" true
   "language" "python" "id" "demo"})

(defdescribe mcp-and-bytes
  (it "prints an MCP answer by its op, not by the tool name"
      (let [answer {"op" "mcp/call" "server" "docs" "tool" "publish" "is_error" false
                    "content" [{"type" "text" "text" "found 2"}
                               {"type" "image" "mimeType" "image/png" "data" "AAAA"}
                               {"type" "resource" "resource" {"uri" "note://1" "text" "body"}}]}]
        (expect (= "found 2\n[image · image/png · 3 B]\nbody" (results/text "docs.publish" answer)))
        (expect (= "error: boom" (results/text "docs.x" (assoc answer "is_error" true
                                                               "content" [{"type" "text" "text" "boom"}]))))
        (expect (= "{\"n\":1}" (results/text "docs.x" (assoc answer "content" [] "structured_content" {"n" 1}))))
        (expect (= "Review a change\nuser: look at x"
                   (results/text "docs.prompts.review"
                                 {"op" "mcp/prompt" "description" "Review a change" "text" "user: look at x"})))))
  (it "prints bytes as their text or their size"
      (expect (= "hello\nworld" (pr-str (.getBytes "hello\nworld" "UTF-8"))))
      (expect (= "<2 kB binary data>" (pr-str (byte-array 2048 (unchecked-byte 0xff)))))
      (let [lines (str/split-lines (pr-str (.getBytes (str/join "\n" (range 50)) "UTF-8")))]
        (expect (= 20 (count lines)))
        (expect (str/starts-with? (last lines) "… 31 more lines, 139 B")))))

(defdescribe other-tools
  (it "prints one line per hit, member or attachment"
      (expect (= "py.run_tests · Run tests" (results/text "apropos" hits)))
      (expect (= "abc · running · Build" (results/text "council.members" members)))
      (expect (= "a1 · demo.txt · 12 B" (results/text "list_attachments" attachments)))
      (expect (= "a1 · demo.txt · 12 B" (results/text "session.get_attachment" (first attachments))))
      (expect (= "a1 · demo.txt · 12 B\nb2 · notes.md · 1.5 kB"
                 (results/text "list_attachments"
                               [{"id" "a1" "filename" "demo.txt" "size" 12}
                                {"id" "b2" "filename" "notes.md" "size" 1536}]))))

  (it "prints the record of a child"
      (expect (= (str "a18 · completed · 42 iterations\n"
                      "result Compact prints done\n"
                      "error stopped at tool")
                 (results/text "council.record"
                               {"id" "a18" "session_id" "s1" "status" "completed"
                                "iterations_used" 42
                                "result" "Compact prints done\nsecond line"
                                "error" "stopped at tool\nstack"})))
      (expect (= "s1 · running\nquestion Can I push?" 
                 (results/text "council.record" {"session_id" "s1" "status" "running"
                                                  "question" "Can I push?\nmore"}))))

  (it "prints a publication"
      (expect (= "#124 · thread 12 · Build votes · 3 pinged"
                 (results/text "council.publish"
                               {"entry_id" 124 "thread_id" 12 "title" "Build votes"
                                "content" "Vote yes"
                                "recipients" [{"session_id" "a"} {"session_id" "b"}
                                              {"session_id" "c"}]})))
      (expect (= "#7 · Vote yes · 1 pinged"
                 (results/text "council.publish"
                               {"entry_id" 7 "title" "" "content" "Vote yes\nsecond"
                                "recipients" [{"session_id" "a"}]}))))

  (it "prints a task wait as its handles and outcomes"
      (expect (= "1 done · 1 running\n#0 done · 42 passed"
                 (results/text "session.task_wait"
                               {"done" [0] "pending" [1]
                                "outcomes" [{"state" "done" "value" "42 passed"}]})))
      (expect (= "1 done\n#0 failed · failed in tool"
                 (results/text "task_wait"
                               {"done" [0] "pending" []
                                "outcomes" [{"state" "failed" "message" "failed in tool"
                                             "error" {"code" "x"}}]}))))

  (it "prints a shell task as its whole output"
      ;; A character of the print is the same character of :stdout.
      (let [out (str/join "\n" (map #(str "  line " % (apply str (repeat 300 "x"))) (range 400)))
            result (results/hint "bash" {:exit 0 :stdout (str out "\n") :stderr ""})]
        (expect (= out (results/text "bash" {:exit 0 :stdout (str out "\n") :stderr ""})))
        (expect (= out (printed result)))
        ;; In a collection it is one line: how it ended.
        (expect (= "[✓ exit 0]" (printed [result]))))
      (expect (= "✓ exit 0" (results/text "bash" {:exit 0 :stdout "\n" :stderr ""})))
      ;; The process library names its streams :out and :err.
      (expect (= "all good" (results/text "bash" {:exit 0 :out "all good\n" :err nil}))))

  (it "prints the errors of a shell task and how it failed"
      (expect (= "all good\n[stderr]\nwarn"
                 (results/text "bash" {:exit 0 :stdout "all good\n" :stderr "warn"})))
      (expect (= "  src/main.rs:42:13 error[E0308]\n✗ exit 101 · pid 4821"
                 (results/text "bash" {:exit 101 :pid 4821
                                       :stdout "  src/main.rs:42:13 error[E0308]\n" :stderr ""})))
      (let [noise (str/join "\n" (map #(str "Compiling " %) (range 60)))]
        (expect (= (str "[stderr]\n" noise "\n✗ exit 1")
                   (results/text "bash" {:exit 1 :stdout "" :stderr noise})))
        ;; Progress of a command that worked stays short.
        (expect (str/ends-with? (results/text "bash" {:exit 0 :stdout "" :stderr noise})
                                "\n… 40 more lines in :stderr"))))

  (it "prints a shell wait as its counts"
      (expect (= "2 done · 1 running"
                 (results/text "bash_wait" {:done [1 2] :pending [3]}))))

  (it "prints a REPL evaluation"
      (expect (= "4950" (results/text "py.repl_eval" repl-eval)))
      (expect (= "failed: NameError: name 'customer' is not defined\n  line 3"
                 (results/text "py.repl_eval"
                               {"value" "" "output" "" "is_running" true
                                "error" "NameError: name 'customer' is not defined\nline 3"})))
      (expect (= "done\n↳ repaired: closed a parenthesis"
                 (results/text "repl_eval" {"value" "done" "output" "" "error" ""
                                            "repairs" ["closed a parenthesis"]})))
      (expect (= "printed" (results/text "repl_eval" {"value" "" "output" "printed\n" "error" ""})))
      (expect (= "finished" (results/text "repl_eval" {"value" "" "output" "" "error" ""}))))

  (it "prints a REPL session"
      (expect (= "running · python · /repo\nvenv 3.13"
                 (results/text "repl_start" {"language" "python" "id" "demo" "directory" "/repo"
                                             "command" ["python"] "is_running" true
                                             "detail" "venv 3.13"})))
      (expect (= "stopped · python · /repo"
                 (results/text "py.repl_stop" {"language" "python" "directory" "/repo"
                                               "is_running" false}))))

  (it "leaves a value of another shape alone"
      (expect (nil? (results/text "council.members" "abc")))
      (expect (nil? (results/text "council.members" {"count" 1})))
      (expect (nil? (results/text "grep" {"matches" 2})))))

(defdescribe caps
  (it "keeps 20 lines and names the lines left out"
      (let [rows (mapv (fn [n] {"name" (str "t" n) "kind" "tool" "body" "b"}) (range 25))]
        (expect (= (str (str/join "\n" (map #(str "t" % " · b") (range 20)))
                        "\n… 5 more lines in the value")
                   (results/text "apropos" rows)))))

  (it "keeps 200 characters of one line"
      (expect (= (str (apply str (repeat 199 "x")) "…")
                 (results/text "apropos" [{"name" (apply str (repeat 300 "x"))
                                          "kind" "tool" "body" ""}]))))

  (it "names a size in the largest unit that fits"
      (expect (= "a · f · 12 B" (results/text "list_attachments" [{"id" "a" "filename" "f" "size" 12}])))
      (expect (= "a · f · 1.5 kB"
                 (results/text "list_attachments" [{"id" "a" "filename" "f" "size" 1536}])))
      (expect (= "a · f · 2 MB"
                 (results/text "list_attachments" [{"id" "a" "filename" "f" "size" 2097152}])))))

(defdescribe other-print
  (it "prints a row value short inside a collection"
      (expect (= "[abc · running · Build]" (printed [(results/hint "council.members" members)])))
      (expect (= members (results/hint "council.members" members))))

  (it "prints a changed shell result as data"
      (let [result (results/hint "bash" {:exit 0 :out "yes" :err ""})]
        (expect (= "yes" (printed result)))
        (expect (= (printed (assoc (with-meta result nil) :out "no"))
                   (printed (assoc result :out "no")))))))

(defdescribe shell-task
  (it "prints a handle short"
      (expect (= "running · pid 431 · cargo test"
                 (printed (processes/->ShellJob 431 "cargo test"
                                                {:snapshot (atom {"status" "running"})}))))))

(defdescribe shared-contract
  (it "matches every case of the shared compact-results fixture"
      (let [path (System/getenv "VIS_COMPACT_RESULTS")]
        (if (str/blank? path)
          (expect true)
          (doseq [{:strs [tool value text]} (json/parse-string (slurp path) true)]
            (expect (= text (results/text tool value))))))))

(defdescribe project-summaries
  (it "recognizes SDK fields across aliases and skips unrelated answers"
      (doseq [[tool value] [["java.check" {"files" 1 "diagnostics" []}]
                            ["rust.workspace" {"root" "." "packages" []}]
                            ["go.run_tests" report]
                            ["zig.build" {"language" "zig"}]
                            ["lua.repl_eval" {"id" 1 "value" 42 "is_running" true}]]]
        (expect (= "SDK text" (results/text tool (assoc value "text" "SDK text")))))
      (expect (nil? (results/text "server.check" {"text" "raw" "diagnostics" []})))
      (expect (nil? (results/text "server.other" {"text" "raw" "language" "zig"}))))

  (it "prints SDK text unchanged and keeps the fields"
      (doseq [[tool value] [["rs.check" {"diagnostics" [] "files" 1}]
                            ["rs.workspace" {"root" "." "packages" []}]
                            ["py.format" {"changed" [] "unchanged" []}]
                            ["py.repl_status" {"state" "ready" "is_running" true}]
                            ["rs.run_tests" report]]]
        (let [raw (assoc value "text" "summary" "language" "rust")
              result (results/hint tool raw)]
          (expect (= "summary" (printed result)))
          (expect (not (contains? result "text")))
          (expect (= (dissoc raw "text") result))
          (expect (= result (json/parse-string (json/generate-string result))))))))

(defdescribe unrelated-results
  (it "keeps arbitrary data when the tool happens to share a renderer name"
      (doseq [[tool value] [["blog.publish" {"url" "https://x"}]
                            ["x.format_code" {"changed" true "unchanged" false}]
                            ["x.run_tests" {"passed" 1 "failures" true}]]]
        (expect (nil? (results/text tool value)))
        (expect (identical? value (results/hint tool value))))))
