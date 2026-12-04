;; From this repository: /absolute/path/to/bb --classpath src generate_ui.clj
(require '[babashka.fs :as fs]
         '[ui.generator :as generator])

(let [root (fs/parent (fs/absolutize *file*))
      sources (generator/sources root)
      output (fs/create-dirs (fs/path root "generated"))]
  (doseq [[name text] sources]
    (spit (fs/file output name) text :encoding "UTF-8")))
