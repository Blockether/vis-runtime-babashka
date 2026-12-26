(ns vis.internal.wire
  (:require [clojure.string :as str]))

(defn error-text
  "The text of an error, or nil. The class names an error of the JVM: many have no text."
  [^Throwable e]
  (let [text (ex-message e)]
    (cond (instance? clojure.lang.ExceptionInfo e) (not-empty text)
          (str/blank? text) (.getSimpleName (class e))
          :else (str (.getSimpleName (class e)) ": " text))))

(defn- wire-key
  [k]
  (cond (or (keyword? k) (symbol? k)) (let [k
                                            (name k)

                                            k
                                            (if (str/ends-with? k "?")
                                              (str (when-not (str/starts-with? k "is-") "is-")
                                                   (subs k 0 (dec (count k))))
                                              k)]

                                        (str/replace k "-" "_"))
        (nil? k) "null"
        :else (str k)))

(defn value
  [item]
  (cond (map? item) (reduce-kv (fn [m k v]
                                  (let [key (wire-key k)]
                                    (when (contains? m key)
                                      (throw (ex-info (str "Ambiguous wire key " key) {})))
                                    (assoc m key (value v))))
                                {}
                                item)
        (coll? item) (mapv value item)
        (or (integer? item) (nil? item) (boolean? item) (string? item)) item
        (number? item) (let [n (double item)]
                          (when (Double/isFinite n) n))
        (keyword? item) (subs (str item) 1)
        (instance? java.time.Instant item) (.toEpochMilli item)
        (instance? java.util.Date item) (.getTime item)
        :else (str item)))
