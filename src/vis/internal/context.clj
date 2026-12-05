(ns vis.internal.context
  "The services available to the current Vis call.")

(def ^:dynamic ^:no-doc *context* {})

(defn ^:no-doc call!
  [service payload]
  (if-let [invoke (::invoke *context*)]
    (invoke service payload)
    (throw (ex-info "No Vis host service is bound." {:code "unavailable" :vis/service service}))))
