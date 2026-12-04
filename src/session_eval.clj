(ns session-eval
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

;; Keep the read order of the legacy worker. It ships without this file.
(def ^:private eof (Object.))

(defn eval-form
  "Keep the source of a named helper for the local inventory."
  [guest form]
  (if (and (seq? form) (= 'do (first form)))
    (reduce (fn [_ child] (eval-form guest child)) nil (rest form))
    (let [value (eval form)]
      (when (seq? form)
        (let [[op name] form]
          (when (and (symbol? name) (contains? '#{def defn defn- defmacro} op))
            (when-let [v (get (ns-interns guest) name)]
              (if (or (not= op 'def) (fn? @v))
                (alter-meta! v assoc ::source form)
                (alter-meta! v dissoc ::source))))))
      value)))

(defn definitions
  "List guest names or show the source of a named helper."
  [guest host-slots target]
  (let [owned (apply dissoc (ns-interns guest) (map symbol (keys host-slots)))
        row (fn [[sym v]] {"name" (str sym) "kind" (if (::source (meta v)) "helper" "value")})]
    (if (nil? target)
      (mapv row (sort-by key owned))
      (when-let [entry (find owned (symbol (str target)))]
        (if-let [source (::source (meta (val entry)))] (pr-str source) (row entry))))))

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
