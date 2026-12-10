(ns session-eval
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

(def ^:private eof (Object.))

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

(defn definitions
  "List guest definitions, or describe one by name."
  [guest excluded target]
  (let [owned (apply dissoc (ns-interns guest) excluded)
        row (fn [[sym _]] {"name" (str sym) "kind" "value"})]
    (if (nil? target)
      (mapv row (sort-by key owned))
      (some-> (find owned (symbol (str target))) row))))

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
