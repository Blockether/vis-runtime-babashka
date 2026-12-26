(ns shell-text-test
  (:require [clojure.string :as str]
            [lazytest.core :refer [defdescribe expect it]]
            [vis.internal.shell-text :as shell-text]))

(defn- pages
  "Serve `size` bytes of x, as the host does."
  [size asked]
  (fn [{:keys [stream offset limit]}]
    (swap! asked conj [stream offset])
    (let [next (min size (+ offset limit))]
      {"text" (apply str (repeat (- next offset) "x")) "next" next "size" size})))

(defdescribe whole-text
  (it "joins the pages of a stream"
      (let [asked (atom [])]
        (expect (= 300000 (count (shell-text/whole (pages 300000 asked) "stderr"))))
        (expect (= [["stderr" 0] ["stderr" 262144]] @asked))
        (expect (= "" (shell-text/whole (pages 0 asked) "stdout")))))

  (it "leaves out the middle of a very long stream and says so"
      (let [text (shell-text/whole (pages 20000000 (atom [])) "stdout")]
        (expect (re-find #"\n… 3[.,]\d MB left out of the middle …\n" text))
        (expect (str/ends-with? text "xxx"))
        (expect (< 16000000 (count text) 16400000)))))
