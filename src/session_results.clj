(ns session-results
  "Compact prints for language tool results.
   The short text is a hint on the map. Every key stays reachable, and the JSON
   form and the checkpoint form keep the same data."
  (:require [clojure.string :as str])
  (:import [java.util Locale]))

(def language-tools
  "The tools whose results print as a short report."
  #{"run_tests" "lint_code" "check_syntax" "format_code"})

(def ^:private text-key ::text)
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
  (let [text (text-key (meta m))]
    (cond
      ;; A changed map keeps its metadata, and its old text would then lie.
      (and text (= (data-key (meta m)) m))
      (.write w ^String (if *nested* (head-line text) text))

      :else (binding [*nested* true] (plain m w)))))

(defn- install-print! [class-name]
  (when-let [plain (get plain-print class-name)]
    (defmethod print-method class-name [m w] (print-hint m w plain))))

(doseq [class-name (keys plain-print)] (install-print! class-name))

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

(defn text
  "The short print of a language tool result, or nil for any other value."
  [tool value]
  (when (and (contains? language-tools tool) (map? value))
    (not-empty
     (case tool
       "run_tests" (when (and (contains? value "passed") (contains? value "failures"))
                     (tests-text value))
       "lint_code" (when (and (contains? value "diagnostics") (contains? value "files"))
                     (lint-text value))
       "check_syntax" (when (contains? value "diagnostics") (syntax-text value))
       "format_code" (when (and (contains? value "changed") (contains? value "unchanged"))
                       (format-text value))
       nil))))

(defn hint
  "Mark a language tool result so that a print shows the short report. The map
   keeps every key, and its JSON form and checkpoint form stay the same."
  [tool value]
  (if-let [short (text tool value)]
    (vary-meta value assoc text-key short data-key value)
    value))
