(ns vis.ui.picture
  (:refer-clojure :exclude [type])
  (:require [vis.internal.media-source :as source]
            [vis.internal.view-schema :as schema]))

(defn type
  "Read the media type from the first bytes of a picture, or return nil."
  [data]
  (let [limit (schema/source-rule :picture "probe_bytes")
        data (cond
               (bytes? data) (byte-array (take limit data))
               (sequential? data) (byte-array (map unchecked-byte (take limit data)))
               :else data)]
    (:media-type (source/request "picture" (assoc (source/source data) "type_only" true)))))
