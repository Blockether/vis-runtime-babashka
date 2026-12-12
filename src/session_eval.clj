(ns session-eval
  (:require [clojure.string :as str])
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

(def ^:private eof (Object.))

(def ^:dynamic *at*
  "An atom with the position of the form that is being evaluated, or nil.
   A failed block names this form, because Babashka gives a runtime error no
   position of its own."
  nil)

(def ^:dynamic *form-text*
  "The source text of the form that is being evaluated, or nil."
  nil)

(defn- form-at
  "The 1-based `{:line :column}` that the reader put on `form`, or nil.
   Only a collection keeps them."
  [form]
  (let [{:keys [line column]} (when (coll? form) (meta form))]
    (when (and (pos-int? line) (pos-int? column)) {:line line :column column})))

(defn- line-starts
  "The offset of each line start in `source`."
  [^String source]
  (loop [at 0 starts [0]]
    (if-some [lf (str/index-of source "\n" at)]
      (recur (inc lf) (conj starts (inc lf)))
      starts)))

(defn- slice
  "The source text from a form position to the reader position after it."
  [^String source starts {:keys [line column end-line end-column]}]
  (let [offset (fn [row col]
                 (when (and (pos-int? row) (pos-int? col) (<= row (count starts)))
                   (+ (nth starts (dec row)) (dec col))))
        start (offset line column)
        end (offset end-line end-column)]
    (when (and start end (<= 0 start end) (<= end (count source)))
      (subs source start end))))

(defn definitions
  "List guest definitions, or describe one by name."
  [guest excluded target]
  (let [owned (apply dissoc (ns-interns guest) excluded)
        row (fn [[sym _]] {"name" (str sym) "kind" "value"})]
    (if (nil? target)
      (mapv row (sort-by key owned))
      (some-> (find owned (symbol (str target))) row))))

(defn- literal-value?
  "True when `form` is a value that the reader and the evaluator do no work for."
  [form]
  (or (nil? form) (boolean? form) (number? form) (string? form) (keyword? form)
      (char? form) (uuid? form)))

(defn- inert-init?
  "True when evaluating `form` starts no work and keeps no hidden state."
  [form]
  (or (literal-value? form)
      (and (seq? form) (contains? '#{fn fn* quote} (first form)))))

(def ^:private inert-heads
  "Forms that only load a namespace, declare or define a function."
  '#{defn defn- defmacro defmacro- declare require use import
     refer refer-clojure alias})

(defn inert?
  "True when replaying `form` runs no side effect and needs no live object.
   A checkpoint runs only these forms again."
  [form]
  (and (seq? form)
       (let [head (first form)]
         (cond
           (contains? inert-heads head) true
           (contains? '#{def defonce} head) (or (= 2 (count form)) (inert-init? (nth form 2)))
           (= 'do head) (every? inert? (rest form))
           :else false))))

(defn- definition-name
  "The guest var that `form` defines, or nil when it defines none."
  [form]
  (let [name (second form)]
    (when (and (contains? '#{defn defn- defmacro defmacro- def defonce} (first form))
               (symbol? name))
      name)))

(defn definition
  "The inert definition in `form` as `{:name sym-or-nil :source text}`, or nil.
   A definition that would run work or keep a live object when replayed is not
   inert, and its value travels in the checkpoint rows instead."
  [form source]
  (when (and (string? source) (inert? form))
    {:name (definition-name form) :source source}))

(defn read-block
  "Read and consume each form in order. Return the last result."
  [guest source consume!]
  (let [starts (line-starts source)]
    (with-open [r (LineNumberingPushbackReader. (StringReader. source))]
      (binding [*ns* guest]
        (loop [result nil]
          (let [form (binding [*read-eval* false]
                       (read {:eof eof :read-cond :allow :features #{:bb}} r))]
            (if (identical? eof form)
              result
              (let [at (some-> (form-at form)
                               (assoc :end-line (.getLineNumber r)
                                      :end-column (.getColumnNumber r)))]
                (when *at* (reset! *at* at))
                (recur (binding [*form-text* (when at (slice source starts at))]
                         (consume! form)))))))))))
