(ns session-eval
  (:require [clojure.string :as str]
            [session-wire :as wire])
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

(def ^:private ^:dynamic *fold-site* nil)

(defn fold-span
  "Confirm both the called function and the reader's original string object."
  [target literal]
  (when (and (identical? target (:target *fold-site*))
             (identical? literal (:literal *fold-site*)))
    (:span *fold-site*)))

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

(defn- offset [starts row col]
  (when (and (pos-int? row) (pos-int? col) (<= row (count starts)))
    (+ (nth starts (dec row)) (dec col))))

(def ^:private fold-text
  #"\([\s,]*fold-session[\s,]+\"([^\"\\]*)\"[\s,]+\"([^\"\\]+)\"[\s,]*\)")

(def ^:private printed-fold-text
  (re-pattern (str "\\([\\s,]*println[\\s,]*" fold-text "[\\s,]*\\)")))

(defn- fold-site
  "Only the current top-level form, with two literal inputs. Strings lose
   reader positions, so also check the spelling of this exact form."
  [form text source start]
  (when (and text (seq? form))
    (let [printed? (and (= 'println (first form)) (= 2 (count form))
                        (identical? #'clojure.core/println (resolve 'println)))
          call (if printed? (second form) form)]
      (when (and (seq? call) (= 'fold-session (first call)) (= 3 (count call))
                 (string? (second call)) (string? (last call)))
        (let [m (re-matcher (if printed? printed-fold-text fold-text) text)
              target (resolve 'fold-session)]
          (when (and (var? target) (.matches m)
                     (= (second call) (.group m 1)) (= (last call) (.group m 2))
                     ;; The reader counts a lone CR as a line break. Our offsets use LF.
                     (not (re-find #"\r(?!\n)" source)))
            (let [from (wire/size (subs source 0 (+ start (.start m 2))))]
              {:target @target
               :literal (last call)
               :span {:start from :end (+ from (wire/size (last call)))}})))))))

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
                                      :end-column (.getColumnNumber r)))
                    start (offset starts (:line at) (:column at))
                    end (offset starts (:end-line at) (:end-column at))
                    text (when (and start end (<= 0 start end (count source)))
                           (subs source start end))]
                (when *at* (reset! *at* at))
                (recur (binding [*form-text* text *fold-site* (fold-site form text source start)]
                         (consume! form)))))))))))
