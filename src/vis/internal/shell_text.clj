(ns vis.internal.shell-text
  "Read the whole text of one shell stream. One answer of the host cannot hold a long text.")

(def ^:private page-bytes 262144)
;; The most text of one stream that a reader holds: its start and its end, in bytes.
(def ^:private head-bytes 4000000)
(def ^:private tail-bytes 12000000)

(defn whole
  "Join the pages of `read-page`, which takes the :stream, :offset and :limit of a page."
  [read-page stream]
  (let [text (StringBuilder.)]
    (loop [offset 0 end nil]
      (if (and end (>= offset end))
        (str text)
        (let [{part "text" next "next" size "size"}
              (read-page {:stream stream :offset offset :limit page-bytes})
              ;; A running command can write faster than this reads.
              end (or end size)
              tail (- end tail-bytes)]
          (.append text ^String part)
          (cond (<= next offset) (str text)
                (and (<= head-bytes next) (< next tail))
                (do (.append text (format "\n… %.1f MB left out of the middle …\n" (/ (- tail next) 1e6)))
                    (recur tail end))
                :else (recur next end)))))))
