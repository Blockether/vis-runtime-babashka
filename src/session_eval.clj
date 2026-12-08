(ns session-eval
  (:require [clojure.string :as str])
  (:import [clojure.lang ExceptionInfo LineNumberingPushbackReader]
           [java.io StringReader]))

;; Keep the read order of the legacy worker. It ships without this file.
(def ^:private eof (Object.))

(defn helper-op? [op] (contains? '#{def defn defn- defmacro} op))

(defn dependency-op? [op] (contains? '#{require import refer alias use declare} op))

(def ^:dynamic *at*
  "An atom with the position of the form that is being evaluated, or nil.
   A failed block names this form, because Babashka gives a runtime error no
   position of its own."
  nil)

(defn- form-at
  "The 1-based `{:line :column}` that the reader put on `form`, or nil.
   Only a collection keeps them."
  [form]
  (let [{:keys [line column]} (when (coll? form) (meta form))]
    (when (and (pos-int? line) (pos-int? column)) {:line line :column column})))

(defn eval-form
  "Keep dependencies and helper forms in the legacy checkpoint order."
  [guest history form]
  (if (and (seq? form) (= 'do (first form)))
    (reduce (fn [_ child]
              (when *at* (reset! *at* (form-at child)))
              (eval-form guest history child))
            nil (rest form))
    (let [value (eval form)]
      (when (seq? form)
        (let [[op name] form]
          (cond (and (symbol? name) (helper-op? op))
                (let [current (some-> (ns-resolve guest name) deref)
                      helper? (or (not= op 'def) (and (fn? current) (not (:vis/transient-tool (meta current)))))]
                  (swap! history update :helpers
                         (fn [rows]
                           (cond-> (filterv #(not= name (first %)) rows)
                             helper? (conj [name form])))))
                (dependency-op? op)
                (swap! history update :dependencies #(if (some #{form} %) % (conj % form))))))
      value)))

(defn definitions
  "List guest names or show the source of a named helper."
  [guest history excluded target]
  (let [owned (apply dissoc (ns-interns guest) excluded)
        forms (into {} (:helpers @history))
        row (fn [[sym _]] {"name" (str sym) "kind" (if (contains? forms sym) "helper" "value")})]
    (if (nil? target)
      (mapv row (sort-by key owned))
      (when-let [entry (find owned (symbol (str target)))]
        (if-let [source (get forms (key entry))] (pr-str source) (row entry))))))

(defn read-block
  "Read and consume each form in order. Return the last result."
  [guest source consume!]
  (with-open [r (LineNumberingPushbackReader. (StringReader. source))]
    (binding [*ns* guest]
      (loop [result nil]
        (let [form (binding [*read-eval* false]
                     (read {:eof eof :read-cond :allow :features #{:bb}} r))]
          (if (identical? eof form)
            result
            (do (when *at*
                  (reset! *at* (some-> (form-at form)
                                       (assoc :end-line (.getLineNumber r)
                                              :end-column (.getColumnNumber r)))))
                (recur (consume! form)))))))))

;; The error text of a failed block. The model reads only this text, so it
;; names the line where the block stopped, with carets under the failing part.

(def ^:private excerpt-width
  "Characters of the failing line that a hint shows around the carets."
  80)

(defn- token-end
  "The column after the token that starts at `col` in `text`."
  ^long [^String text ^long col]
  (let [n (count text)]
    (loop [i col]
      (if (and (< i n) (not (contains? #{\space \, \( \) \[ \] \{ \} \"} (.charAt text i))))
        (recur (inc i))
        (max i (inc col))))))

(defn- form-end
  "The column after the form that opens at `col` of `text`, or nil when it
   does not close on this line."
  [^String text ^long col]
  (let [n (count text)]
    (loop [i col depth 0 string? false]
      (when (< i n)
        (let [c (.charAt text i)]
          (cond string? (cond (= c \\) (recur (+ i 2) depth true)
                              (= c \") (recur (inc i) depth false)
                              :else (recur (inc i) depth true))
                (= c \") (recur (inc i) depth true)
                (= c \;) nil
                (contains? #{\( \[ \{} c) (recur (inc i) (inc depth) false)
                (contains? #{\) \] \}} c) (if (= 1 depth) (inc i) (recur (inc i) (dec depth) false))
                (zero? depth) (token-end text i)
                :else (recur (inc i) depth false)))))))

(defn- excerpt
  "`label: text` and a caret run under `col`..`end` (0-based, `end` exclusive).
   A long line shows `excerpt-width` characters around the carets, with `…`."
  [label text col end]
  (let [^String text (str/replace (str/trimr text) "\t" " ")
        n (count text)
        code (- n (count (str/triml text)))
        col (if (and col (<= 0 col n)) (long col) code)
        ;; Start the carets on code, not on the spaces before it.
        [col end] (let [skip (- n (count (str/triml (subs text col))))]
                    (if (and (< skip n) (> skip col)) [skip (max (long (or end 0)) (inc skip))] [col end]))
        end (if (and end (> (long end) col)) (long end) (or (form-end text col) n))
        cut (if (> n excerpt-width) (max 0 (min (- col (quot excerpt-width 2)) (- n excerpt-width))) 0)
        stop (min n (+ cut excerpt-width))
        prefix (str label ": ")]
    (str prefix (when (pos? cut) "…") (subs text cut stop) (when (< stop n) "…") "\n"
         (str/join (repeat (+ (count prefix) (if (pos? cut) 1 0) (- col cut)) \space))
         (str/join (repeat (max 1 (- (min end stop) col)) \^)))))

(defn- error-at
  "Where `e` says it failed, as 1-based `{:line :column}`, or nil.
   An unclosed bracket names the bracket, not the end of the block."
  [e]
  (let [{:keys [line column] :as data} (ex-data e)
        {:keys [row col]} (:edamame/opened-delimiter-loc data)]
    (cond (and (pos-int? row) (pos-int? col)) {:line row :column col}
          (and (pos-int? line) (pos-int? column)) {:line line :column column})))

(defn error-hint
  "The line of `source` where the block failed, with carets, or nil.
   `at` is the form that was being evaluated: 1-based, with an exclusive end."
  [source e at]
  (let [found (error-at e)
        ;; An analysis error names the start of the form: keep the form's end.
        same? (and found (= (:line found) (:line at)) (= (:column found) (:column at)))
        {:keys [line column end-line end-column]} (if same? at (or found at))
        lines (str/split-lines (str source))]
    (when (and (pos-int? line) (<= line (count lines)))
      (let [text (nth lines (dec line))
            end (cond (= end-line line) (dec end-column)
                      end-line (count text))]
        (when-not (str/blank? text)
          (excerpt line text (some-> column dec) end))))))

(defn error-message
  "The error text of `e`: the class and the message of a JVM exception, the
   message and data of an `ex-info`, and only the message of a Babashka
   read or analysis error."
  [e]
  (let [message (ex-message e)
        data (ex-data e)]
    (cond (not (instance? ExceptionInfo e))
          (str (.getSimpleName (class e)) (when-not (str/blank? message) (str ": " message)))
          (str/blank? message) "The evaluation failed."
          (or (empty? data) (contains? #{:sci/error :sci.error/parse} (:type data))) message
          :else (let [shown (pr-str data)]
                  (str message " " (if (> (count shown) 500) (str (subs shown 0 500) "…") shown))))))
