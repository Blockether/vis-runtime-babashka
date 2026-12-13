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

(defn- literal-spec? [form]
  (and (seq? form) (= 'quote (first form)) (= 2 (count form))
       (let [spec (second form)]
         (or (symbol? spec)
             (and (vector? spec) (symbol? (first spec))
                  (every? #(or (symbol? %) (keyword? %) (and (vector? %) (every? symbol? %))) spec))))))

(defn definition
  "Keep plain functions and literal imports. Data travels as values, never initializers."
  [form source]
  (when (and (seq? form) (string? source))
    (let [[head name & args] form]
      (cond
        (and (contains? '#{defn defn-} head) (simple-symbol? name))
        {:name name :source source}

        (and (= 'def head) (simple-symbol? name) (= 1 (count args))
             (seq? (first args)) (contains? '#{fn fn*} (ffirst args)))
        {:name name :source source}

        (and (contains? '#{require import} head) (seq (rest form))
             (every? #(or (and (= 'import head) (symbol? %)) (literal-spec? %)) (rest form)))
        {:source source}))))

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
