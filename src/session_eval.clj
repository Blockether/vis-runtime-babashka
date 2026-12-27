(ns session-eval
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [session-wire :as wire])
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io PushbackReader StringReader]
           [java.util.concurrent ExecutionException]))

(def ^:private eof (Object.))

(def ^:private own-dir
  "The directory of this runtime. The agent did not write its code."
  (some-> *file* io/file .getAbsoluteFile .getParentFile))

(def ^:private max-line-chars 200)
(def ^:private context-lines 2)

(def ^:dynamic *at*
  "An atom with the `[start end]` offsets of the form that is being evaluated, or nil.
   A failed block names this form when the error gives no place in the block."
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

(defn- read-form [r]
  (binding [*read-eval* false]
    (read {:eof eof :read-cond :allow :features #{:bb}} r)))

(defn failure
  "The error that a person reads as `:error`, and as `:place` the `[line column]` in `file`
   that failed. `:outside` is the `[file line]` that failed when it is not in `file`.
   Babashka wraps an error once with the deepest place that it knows,
   and a future wraps it once more."
  [e file]
  (loop [e e place nil outside nil]
    (let [{:keys [type line column edamame/opened-delimiter-loc] at :file} (ex-data e)
          cause (ex-cause e)
          here (when (= file at) [line column])
          outside (if (and (contains? #{:sci/error :sci.error/parse} type) (string? at) (not here))
                    [at line]
                    outside)]
      (cond
        ;; An unknown place reads as 1:1.
        (and cause (= :sci/error type)) (recur cause (if (contains? #{nil [1 1]} here) place here) outside)
        (and cause (instance? ExecutionException e)) (recur cause place outside)
        (and here (= :sci.error/parse type))
        {:error e :place (if-let [{:keys [row col]} opened-delimiter-loc] [row col] here)}
        :else {:error e :place place :outside outside}))))

(defn- excerpt
  "The failed `line` with a mark, and its neighbours in the same top-level form.
   A file has the numbers that `show` gives. In an earlier block they name nothing."
  [lines line numbered?]
  (let [top? #(str/starts-with? % "(")
        [before [failed & after]] (split-at (dec line) (take (+ line context-lines) lines))
        before (if (or (nil? failed) (top? failed)) []
                   (let [near (take-last context-lines before)
                         start (last (keep-indexed (fn [i text] (when (top? text) i)) near))]
                     (drop (or start 0) near)))
        rows (map-indexed (fn [i text] [(+ (- line (count before)) i) (str/trimr text)])
                          (concat before (when failed [failed]) (take-while (complement top?) after)))
        width (count (str (first (last rows))))]
    (when (some (comp seq second) rows)
      (str/join (for [[at text] rows]
                  (str "\n" (if (= at line) "> " "  ")
                       (when numbered? (format (str "%" width "d\u2502 ") at))
                       (subs text 0 (min max-line-chars (count text)))))))))

(defn- helper-place
  "The failed line in the definition of an earlier block."
  [guest definitions [file line]]
  (some (fn [{:keys [name source]}]
          (let [{at :file start :line} (some->> name (ns-resolve guest) meta)
                row (when (and (= file at) (pos-int? start)) (- line start))
                lines (when (and row (<= 0 row)) (str/split-lines source))]
            (when (< -1 (or row -1) (count lines))
              (str "in " name (excerpt lines (inc row) false)))))
        definitions))

(defn- project-file [path]
  (let [file (io/file path)]
    (when (and (.isAbsolute file) (.isFile file)
               (not (and own-dir (.startsWith (.toPath file) (.toPath own-dir))))
               (not (re-find #"[/\\]\.(m2|gitlibs)[/\\]" path)))
      file)))

(defn- shown-path
  "The path as the agent writes it: from the current directory when it is below it."
  [file]
  (let [path (.normalize (.toPath file))
        cwd (.normalize (.toPath (.getAbsoluteFile (io/file ""))))]
    (str (if (.startsWith path cwd) (.relativize cwd path) path))))

(defn outside-place
  "The code outside this block that failed: `in helper` or `in file:line` and its lines, or nil.
   The place in this block is then only the call."
  [guest definitions [file line :as place]]
  (when (and file (pos-int? line))
    (or (helper-place guest definitions place)
        (when-let [found (project-file file)]
          (str "in " (shown-path found) ":" line
               (try (with-open [r (io/reader found)] (excerpt (line-seq r) line true))
                    ;; The place helps even when the session cannot read the file.
                    (catch java.io.IOException _ nil)))))))

(defn place-span
  "The `[start end]` offsets of the form at `[line column]`, or of the rest of its line."
  [^String source [line column]]
  (when-let [start (offset (line-starts source) line column)]
    (when (< -1 start (count source))
      (let [text (subs source start)]
        [start (try
                 (with-open [r (PushbackReader. (StringReader. text))]
                   (read-form r)
                   (- (count source) (count (slurp r))))
                 (catch Exception _ (+ start (count (first (str/split-lines text))))))]))))

(defn read-block
  "Read and consume each form in order. Return the last result."
  [guest source consume!]
  (let [starts (line-starts source)]
    (with-open [r (LineNumberingPushbackReader. (StringReader. source))]
      (binding [*ns* guest]
        (loop [result nil]
          (when *at* (reset! *at* nil))
          (let [form (read-form r)]
            (if (identical? eof form)
              result
              (let [at (some-> (form-at form)
                               (assoc :end-line (.getLineNumber r)
                                      :end-column (.getColumnNumber r)))
                    start (offset starts (:line at) (:column at))
                    end (offset starts (:end-line at) (:end-column at))
                    text (when (and start end (<= 0 start end (count source)))
                           (subs source start end))]
                (when (and *at* text) (reset! *at* [start end]))
                (recur (binding [*form-text* text *fold-site* (fold-site form text source start)]
                         (consume! form)))))))))))
