(ns session-results
  "Compact prints for language tool results.
   The short text is a hint on the map. Every key stays reachable, and the JSON
   form and the checkpoint form keep the same data."
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets]
           [java.util Locale]))

(def language-tools
  "The tools whose results print as a short report."
  #{"run_tests" "lint_code" "check_syntax" "format_code"})

(def ^:private text-key ::text)
(def ^:private head-key ::head)
(def ^:private data-key ::data)

;; Printing -------------------------------------------------------------------

(defonce ^:private plain-print
  ;; The printers Babashka installed, so a value without a hint keeps its shape.
  (into {} (keep (fn [class-name]
                   (when-let [print-value (get-method print-method class-name)]
                     [class-name print-value])))
        [clojure.lang.PersistentArrayMap clojure.lang.PersistentHashMap
         clojure.lang.PersistentVector clojure.lang.PersistentList
         clojure.lang.Cons clojure.lang.LazySeq]))

(def ^:private ^:dynamic *nested*
  "True while a collection prints. A nested report shows its first line only."
  false)

(defn- head-line [text] (first (str/split-lines text)))

(defn- print-hint [m ^java.io.Writer w plain]
  (let [{text text-key head head-key data data-key} (meta m)]
    (cond
      ;; A changed map keeps its metadata, and its old text would then lie.
      (and text (= data m))
      (.write w ^String (if *nested* (or head (head-line text)) (force text)))

      :else (binding [*nested* true] (plain m w)))))

(defn- install-print! [class-name]
  (when-let [plain (get plain-print class-name)]
    (defmethod print-method class-name [m w] (print-hint m w plain))))

(doseq [class-name (keys plain-print)] (install-print! class-name))

(declare bytes-text)

;; Bytes print as their text or their size, never as an object address. An
;; attachment read is bytes; this keeps its print short and useful.
(defmethod print-method (Class/forName "[B") [data ^java.io.Writer w]
  (let [text (bytes-text data)
        ^String shown (if *nested* (head-line text) text)]
    (.write w shown)))

;; Text -----------------------------------------------------------------------

(defn- plural [one many n] (str n " " (if (= 1 n) one many)))

(defn- duration [ms]
  (when (and (integer? ms) (pos? ms))
    (if (< ms 1000)
      (str ms "ms")
      (str (String/format Locale/ROOT "%.2f" (to-array [(/ ms 1000.0)])) "s"))))

(defn- percentage [value]
  (when (number? value) (String/format Locale/ROOT "%.1f%%" (to-array [(double value)]))))

(defn- place
  "`path`, `path:line` or `path:line:column`, as a compiler prints a place."
  [path line column]
  (str (or (not-empty path) "source")
       (when (and (integer? line) (pos? line))
         (str ":" line (when (and (integer? column) (pos? column)) (str ":" column))))))

(defn- site [{:strs [path line column]}] (place path line column))

(defn- join [parts] (str/join " · " (remove nil? parts)))

(defn- finding
  "One line for a finding. The count is the number of places that it names."
  [{:strs [level rule message count]}]
  (str/join " " (remove nil? [level (not-empty rule) (not-empty message)
                              (when (and (integer? count) (< 1 count)) (str "×" count))])))

(defn- finding-lines
  "Every place of a repeated finding: the first one, then the rest in file order."
  [rows]
  (mapcat (fn [{:strs [also] :as row}]
            (cons (finding row)
                  (map #(str "  " (site %)) (cons row (sort-by #(get % "position") also)))))
          rows))

(defn- coverage-line [{:strs [unit covered total percent]}]
  (when (and (integer? covered) (integer? total))
    (str "coverage " (or (percentage percent)
                         (when (pos? total) (percentage (* 100.0 (/ covered total)))))
         " (" covered "/" total (when (not-empty unit) (str " " unit)) ")")))

(defn- block [head rows]
  (str/join "\n" (cons (join head) rows)))

(defn- failure-line [{:strs [test path line message]}]
  (str "  " (place path line nil) (when (not-empty test) (str " " test ":")) " " message))

(defn- tests-text [{:strs [total passed failed skipped duration_ms failures coverage]}]
  (let [counts (remove nil? [(when (pos? (or passed 0)) (str passed " passed"))
                             (when (pos? (or failed 0)) (str failed " failed"))
                             (when (pos? (or skipped 0)) (str skipped " skipped"))])
        head (remove nil? (concat counts [(coverage-line coverage)] [(duration duration_ms)]))]
    (cond
      (seq head) (block (if (seq counts) head (concat [(plural "test" "tests" (or total 0))] head))
                        (map failure-line failures))
      (integer? total) (plural "test" "tests" total))))

(defn- finding-count [diagnostics level]
  (count (filter #(= level (get % "level")) diagnostics)))

(defn- findings-head
  [files errors warnings]
  (remove nil? [(when (pos? (or errors 0)) (plural "error" "errors" (or errors 0)))
                (when (pos? (or warnings 0)) (plural "warning" "warnings" (or warnings 0)))
                (when (integer? files) (plural "file" "files" files))]))

(defn- findings-text [head diagnostics]
  (when (seq head) (block head (finding-lines diagnostics))))

(defn- clean-head [files] (remove nil? [(when (integer? files) (plural "file" "files" files)) "clean"]))

(defn- lint-text [{:strs [files errors warnings diagnostics] :as result}]
  (if (true? (get result "is_clean"))
    (findings-text (clean-head files) diagnostics)
    (let [head (findings-head files errors warnings)
          counted (pos? (+ (or errors 0) (or warnings 0)))]
      (findings-text (cond-> head (not counted) (conj "not clean")) diagnostics))))

(defn- syntax-text [{:strs [files diagnostics] :as result}]
  (if (true? (get result "is_clean"))
    (findings-text (clean-head files) diagnostics)
    (findings-text (findings-head files (finding-count diagnostics "error")
                                  (finding-count diagnostics "warning"))
                   diagnostics)))

(defn- format-text [{:strs [changed unchanged lines_added lines_removed]}]
  (let [changed (count (or changed []))
        unchanged (count (or unchanged []))]
    (join [(if (zero? changed) "no changes" (str changed " changed"))
           (str unchanged " unchanged")
           (when (or (pos? (or lines_added 0)) (pos? (or lines_removed 0)))
             (str "+" (or lines_added 0) " -" (or lines_removed 0)))])))

(def ^:private max-lines
  "The most lines that a short print shows."
  20)

(def ^:private max-chars
  "The most characters of one line in a short print."
  200)

(defn- verb
  "The last segment of a tool name: `council.members` gives `members`."
  [tool]
  (let [at (str/last-index-of tool ".")]
    (if at (subs tool (inc at)) tool)))

(defn- field
  "Read a name from a map that holds text keys or keyword keys."
  [m k]
  (let [text (get m k ::missing)]
    (if (= ::missing text) (get m (keyword k)) text)))

(defn- shown
  "The text of a plain value, or nil when it says nothing."
  [value]
  (cond
    (or (nil? value) (false? value)) nil
    (keyword? value) (name value)
    (string? value) (not-empty (str/trim value))
    (coll? value) nil
    :else (not-empty (str value))))

(defn- parts [row names] (join (keep #(shown (field row %)) names)))

(defn- text-lines
  "The lines of a text, without the blank ones."
  [text]
  (when (string? text) (seq (remove str/blank? (str/split-lines text)))))

(defn- rows-text
  "One line per row. A blank row adds no line."
  [value line]
  (let [rows (cond (map? value) [value] (sequential? value) value :else [])
        lines (remove str/blank? (map line rows))]
    (when (seq lines) (str/join "\n" lines))))

(defn- clip-line [line]
  (if (> (count line) max-chars) (str (subs line 0 (dec max-chars)) "…") line))

(defn- limited
  "Keep a print under the caps of lines and characters, and name the lines left out."
  [text]
  (let [lines (mapv clip-line (str/split-lines text))
        extra (- (count lines) max-lines)]
    (str/join "\n" (if (pos? extra)
                      (conj (vec (take max-lines lines))
                            (str "… " extra " more lines in the value"))
                      lines))))

(defn- unit [n step label]
  (let [text (String/format Locale/ROOT "%.1f" (to-array [(/ (double n) step)]))]
    (str (str/replace text #"\.0$" "") " " label)))

(defn- byte-size [n]
  (when (and (number? n) (not (neg? n)))
    (cond
      (< n 1024) (str (long n) " B")
      (< n (* 1024 1024)) (unit n 1024 "kB")
      (< n (* 1024 1024 1024)) (unit n (* 1024 1024) "MB")
      :else (unit n (* 1024 1024 1024) "GB"))))

(defn- utf8
  "The text of `data`, or nil when it is not UTF-8 or holds a NUL."
  [^bytes data]
  (try
    (let [text (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                               (.onMalformedInput CodingErrorAction/REPORT)
                               (.onUnmappableCharacter CodingErrorAction/REPORT))
                             (ByteBuffer/wrap data)))]
      (when-not (str/includes? text "\u0000") text))
    (catch CharacterCodingException _ nil)))

(defn bytes-text
  "The short print of bytes: the text within the caps, or the size of binary data."
  [^bytes data]
  (let [size (or (byte-size (alength data)) "0 B")]
    (if-let [text (utf8 data)]
      (let [lines (str/split-lines text)
            room (dec (long max-lines))
            extra (- (count lines) room)]
        (if (pos? extra)
          (str (limited (str/join "\n" (take room lines)))
               "\n… " extra " more lines, " size "; (String. data \"UTF-8\") reads all")
          (if (str/blank? text) (str "<" size " text>") (limited text))))
      (str "<" size " binary data>"))))

(defn- apropos-text [value]
  (rows-text value #(parts % ["name" "body"])))

(defn- members-text [value]
  (rows-text value #(parts % ["session_id" "state" "title"])))

(defn- attachment-line [row]
  (join [(shown (field row "id")) (shown (field row "filename")) (byte-size (field row "size"))]))

(defn- attachments-text [value] (rows-text value attachment-line))

(defn- iterations-line [row]
  (let [used (field row "iterations_used")]
    (when (integer? used) (str used " iterations"))))

(defn- record-text
  "One head line of the child, then its result, error and open questions."
  [value]
  (when (map? value)
    (let [head (join [(or (shown (field value "id")) (shown (field value "session_id")))
                      (shown (field value "status"))
                      (iterations-line value)])
          extra (keep (fn [[label key]]
                        (when-let [text (shown (field value key))]
                          (str label " " (head-line text))))
                      [["result" "result"] ["error" "error"] ["warning" "warning"]
                       ["question" "question"] ["answer" "answer"]])
          lines (remove str/blank? (cons head extra))]
      (when (seq lines) (str/join "\n" lines)))))

(defn- publish-text [value]
  (when (map? value)
    (let [id (field value "entry_id")
          thread (field value "thread_id")
          targets (field value "recipients")
          head (join [(when (integer? id) (str "#" id))
                      (when (and (integer? thread) (pos? thread)) (str "thread " thread))
                      (or (shown (field value "title"))
                          (some-> (field value "content") shown head-line))
                      (when (sequential? targets) (str (count targets) " pinged"))])]
      (not-empty head))))

(defn- outcome-text [outcome]
  (or (shown (field outcome "message"))
      (shown (field outcome "error"))
      (let [value (field outcome "value")]
        (cond (string? value) (head-line value)
              (nil? value) nil
              :else (pr-str value)))))

(defn- done-text
  "A head line of done and running handles, then one line for each outcome."
  [value]
  (let [done (vec (or (field value "done") []))
        pending (vec (or (field value "pending") []))
        head (join [(str (count done) " done")
                    (when (seq pending) (str (count pending) " running"))])
        rows (keep-indexed (fn [at outcome]
                             (join [(str "#" (get done at) " " (or (shown (field outcome "state")) ""))
                                    (outcome-text outcome)]))
                           (or (field value "outcomes") []))]
    (when head (str/join "\n" (remove str/blank? (cons head rows))))))

(defn- repl-eval-text [value]
  (when (map? value)
    (if-let [error (shown (field value "error"))]
      (let [[head & tail] (str/split-lines error)]
        (str/join "\n" (cons (str "failed: " head)
                              (keep #(when-not (str/blank? %) (str "  " (str/trim %))) tail))))
      (let [lines (concat (text-lines (field value "output"))
                          (text-lines (shown (field value "value")))
                          (map #(str "↳ repaired: " %)
                               (keep shown (field value "repairs"))))]
        (if (seq lines) (str/join "\n" lines) "finished")))))

(defn- repl-session-text [value]
  (when (map? value)
    (let [running (field value "is_running")
          head (join [(cond (true? running) "running" (false? running) "stopped")
                      (shown (field value "language"))
                      (shown (field value "directory"))])
          lines (remove str/blank? [head (shown (field value "detail"))])]
      (when (seq lines) (str/join "\n" lines)))))

(defn- shell-head
  "How a finished shell task ended, or nil for any other value."
  [value]
  (when (map? value)
    (let [code (field value "exit") pid (field value "pid")]
      (when (integer? code)
        (join [(if (zero? code) "✓ exit 0" (str "✗ exit " code))
               (when (integer? pid) (str "pid " pid))])))))

(defn- stream-text
  "The text of one stream without its last line ends, or nil when it is blank.
   A result of the process library has :out and :err."
  [value names]
  (let [text (some #(field value %) names)]
    (when (and (string? text) (not (str/blank? text)))
      (str/replace text #"[\r\n]+\z" ""))))

(defn- shell-text
  "The whole output of a finished shell task, as `grep` and `show` print theirs.
   :stdout comes first and unchanged, so a character of the print is the same
   character of :stdout. :stderr follows when there is any. How the task ended comes
   last, and only when the output does not already say that it worked."
  [value]
  (when-let [head (shell-head value)]
    (let [worked? (zero? (field value "exit"))
          out (stream-text value ["stdout" "out"])
          err (stream-text value ["stderr" "err"])
          lines (when (and err worked?) (str/split-lines err))
          extra (- (count lines) (long max-lines))
          ;; Progress and warnings. The whole text is the reason only after a failure.
          err (if (pos? extra)
                (str (str/join "\n" (take max-lines lines)) "\n… " extra " more lines in :stderr")
                err)]
      (str/join "\n" (remove nil? [out
                                   (when err (str "[stderr]\n" err))
                                   (when-not (and worked? (or out err)) head)])))))

(defn- shell-wait-text [value]
  (when (and (map? value) (or (contains? value "done") (contains? value :done)))
    (let [done (count (or (field value "done") []))
          pending (count (or (field value "pending") []))]
      (join [(str done " done") (when (pos? pending) (str pending " running"))]))))

(defn- language-text [tool value]
  (when (and (contains? language-tools tool) (map? value))
    (case tool
      "run_tests" (when (and (contains? value "passed") (contains? value "failures"))
                    (tests-text value))
      "lint_code" (when (and (contains? value "diagnostics") (contains? value "files"))
                    (lint-text value))
      "check_syntax" (when (contains? value "diagnostics") (syntax-text value))
      "format_code" (when (and (sequential? (get value "changed")) (sequential? (get value "unchanged")))
                      (format-text value))
      nil)))

(def ^:private renderers
  "The short print of each tool verb, keyed by the last segment of its name."
  {"apropos" apropos-text
   "attachments" attachments-text
   "list_attachments" attachments-text
   "get_attachment" attachments-text
   "members" members-text
   "record" record-text
   "publish" publish-text
   "task_wait" done-text
   "bash_wait" shell-wait-text
   "repl_eval" repl-eval-text
   "repl_start" repl-session-text
   "repl_status" repl-session-text
   "repl_connect" repl-session-text
   "repl_stop" repl-session-text})

(defn- mcp-block
  "One MCP content block: its text, or what it is and how big."
  [block]
  (if-not (map? block)
    (shown block)
    (let [inner (when (map? (get block "resource")) (get block "resource"))
          data (or (get block "data") (get inner "blob"))]
      (cond
        (= "text" (get block "type")) (get block "text")
        (string? (get inner "text")) (get inner "text")
        :else (str "[" (join [(shown (get block "type"))
                              (shown (or (get block "mimeType") (get inner "mimeType")))
                              (shown (or (get block "uri") (get inner "uri")))
                              (when (string? data) (byte-size (quot (* 3 (count data)) 4)))])
                   "]")))))

(defn- mcp-call-text
  "An MCP tool answer: the text of its content, an error marked."
  [value]
  (let [blocks (when (sequential? (get value "content")) (get value "content"))
        text (str/join "\n" (remove str/blank? (map mcp-block blocks)))
        text (cond
               (not (str/blank? text)) text
               (contains? value "structured_content")
               (json/generate-string (get value "structured_content"))
               :else "(no content)")]
    (if (true? (get value "is_error")) (str "error: " text) text)))

(defn- mcp-prompt-text
  "An MCP prompt: its description, then its messages."
  [value]
  (not-empty (str/join "\n" (keep shown [(some-> (get value "description") shown head-line)
                                          (get value "text")]))))

(def ^:private ops
  "The short print of an MCP answer, keyed by its op. The op, not the tool
   name, picks it, so a server tool named like a Vis verb keeps its print."
  {"mcp/call" mcp-call-text "mcp/prompt" mcp-prompt-text})

(defn- project-fields [operation]
  (case operation
    ("check" "check_syntax" "lint_code") ["files" "diagnostics"]
    "run_tests" ["total" "passed"]
    "build" ["is_built" "artifacts"]
    ("format" "format_code") ["changed" "unchanged"]
    "workspace" ["root" "packages"]
    "repl_eval" ["id" "value" "is_running"]
    (when (str/starts-with? operation "repl_") ["id" "state"])))

(defn- project-text [tool value]
  (when (and (map? value)
             (string? (get value "text"))
             (not (str/starts-with? tool "session."))
             (not (contains? ops (get value "op"))))
    (when-let [fields (project-fields (str/lower-case (verb tool)))]
      (let [language (get value "language")]
        (when (or (and (string? language) (seq language))
                  (every? #(contains? value %) fields))
          (get value "text"))))))

(defn text
  "The short print of a tool result, or nil for any other value."
  [tool value]
  ;; A shared verb does not guarantee a shared result schema.
  (try
    (when (string? tool)
      (or (project-text tool value)
          (when (= "bash" (verb tool)) (shell-text value))
          (let [tool (verb tool)
                op (when (map? value) (get ops (get value "op")))
                short (if op
                        (op value)
                        (or (language-text tool value)
                            (when-let [render (get renderers tool)] (render value))))]
            (when short (not-empty (limited short))))))
    (catch Exception _ nil)))

(defn hint
  "Keep project summaries in print metadata, outside the result fields."
  [tool value]
  (if-let [head (when (= "bash" tool) (shell-head value))]
    ;; An output can be long. Make its print only when someone prints it.
    (vary-meta value assoc text-key (delay (shell-text value)) head-key head data-key value)
    (if-let [short (text tool value)]
      (let [data (if (project-text tool value) (dissoc value "text") value)]
        (vary-meta data assoc text-key short data-key data))
      value)))
