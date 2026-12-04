(ns session-eval
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

;; Keep the read order of the legacy worker. It ships without this file.
(def ^:private eof (Object.))

(defn helper-op? [op] (contains? '#{def defn defn- defmacro} op))

(defn dependency-op? [op] (contains? '#{require import refer alias use declare} op))

(defn eval-form
  "Keep dependencies and helper forms in the legacy checkpoint order."
  [guest history form]
  (if (and (seq? form) (= 'do (first form)))
    (reduce (fn [_ child] (eval-form guest history child)) nil (rest form))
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
            (recur (consume! form))))))))
