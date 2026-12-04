;; Run from the Vis root: clojure -M <this repository>/generate_ui.clj
;; It writes generated/extension_ui.bb next to this file.
(require '[com.blockether.vis.internal.runtime.guest-ui :as ui])

(spit (str (.getParentFile (.getAbsoluteFile (java.io.File. ^String *file*))) "/generated/extension_ui.bb")
      (str ";; Generated from the view schema.\n"
           "(ns vis (:require [vis.extension :as extension] [cheshire.core]))\n"
           "(defn call [surface op opts] (if (= surface \"guest_media\") (extension/ui-media! op opts) (throw (ex-info \"Unknown UI operation.\" {}))))\n"
           (ui/clojure-source)))
