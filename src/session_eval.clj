(ns session-eval
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

;; Keep the read order of the legacy worker. It ships without this file.
(def ^:private eof (Object.))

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
