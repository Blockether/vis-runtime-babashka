(ns package-tool-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [extension-bindings :as bindings]
            [lazytest.core :refer [around-each defdescribe expect it set-ns-context!]])
  (:import [java.io File FileOutputStream]
           [java.lang ProcessHandle]
           [java.util.jar JarEntry JarOutputStream]))

(def ^:private implementation "babashka/extension.bb#ns")

(defn- tool!
  ([op request] (tool! op request {}))
  ([op request environment]
   (let [exe (-> (ProcessHandle/current) .info .command (.orElse nil))
         root (str (fs/parent (fs/absolutize exe)))
         descriptor (json/parse-string (slurp (fs/file root "vis-runtime.json")))
         argv (mapv #(.replace ^String % "${runtime_dir}" root) (get-in descriptor ["commands" "package"]))
         ;; Launch as ./bb, as in the documented package test. Prepare changes directory.
         relative-exe (str "." File/separator (fs/file-name exe))
         result @(process/process (conj (assoc argv 0 relative-exe) op)
                                  {:dir root
                                   :in (if (string? request) request (json/generate-string request))
                                   :extra-env environment
                                   :out :string :err :string})]
     (when-not (zero? (:exit result)) (throw (ex-info (:err result) result)))
     (with-meta (json/parse-string-strict (:out result) true) {:err (:err result)}))))

(defn- fixture!
  [root settings]
  (fs/create-dirs (fs/path root "babashka/src"))
  (spit (fs/file root "babashka/bb.edn") settings)
  root)

(def ^:dynamic *root* nil)

(set-ns-context!
  [(around-each [run]
     (binding [*root* (fs/create-temp-dir {:prefix "vis-bb-package-test-"})]
       (try (run)
            ;; Git writes its objects read-only, and Windows refuses to delete them without :force.
            (finally (fs/delete-tree *root* {:force true})))))])

(defdescribe files-operation
  (it "includes sources and shared directories once, in package-relative form"
      (fixture! *root* "{:paths [\"src\" \"../shared/sub\" \"../shared\"]}")
      (fs/create-dirs (fs/path *root* "shared/sub"))
      (expect (= {:ok true :paths ["babashka" "shared"]}
                 (tool! "files" {:root (str *root*) :implementation implementation}))))

  (it "omits private names when the classpath includes the package root"
      (fixture! *root* "{:paths [\"..\"]}")
      (doseq [name [".git" "deps" "shared"]] (fs/create-dir (fs/path *root* name)))
      (expect (= {:ok true :paths ["babashka" "shared"]}
                 (tool! "files" {:root (str *root*) :implementation implementation}))))

  (it "rejects malformed configuration and paths outside the package"
      (doseq [[settings error] [["{:paths \"src\"}" "invalid-config"]
                                ["{} {}" "invalid-config"]
                                ["{:paths [\"../..\"]}" "invalid-path"]
                                ["{:paths [\"../deps\"]}" "invalid-path"]
                                [(pr-str {:paths [(str "src" File/pathSeparator "other")]}) "invalid-path"]
                                ["{:paths [\"missing\"]}" "invalid-path"]
                                [(pr-str {:paths (vec (repeat 257 "src"))}) "invalid-config"]]]
        (fixture! *root* settings)
        (let [reply (tool! "files" {:root (str *root*) :implementation implementation})]
          (expect (= false (:ok reply)))
          (expect (= error (get-in reply [:error :code]))))))

  (it "rejects symbolic links in a path and in a copied directory"
      (fixture! *root* "{:paths [\"link/../src\"]}")
      (fs/create-sym-link (fs/path *root* "babashka/link") (fs/path *root* "babashka/src"))
      (expect (= "invalid-path" (get-in (tool! "files" {:root (str *root*) :implementation implementation}) [:error :code])))
      (fixture! *root* "{}")
      (expect (= "invalid-path" (get-in (tool! "files" {:root (str *root*) :implementation implementation}) [:error :code])))))

(defn- prepare-request!
  [root settings]
  (let [snapshot (fixture! (fs/path root "snapshot") settings)
        out (fs/create-dirs (fs/path root "out"))
        cache (fs/create-dirs (fs/path root "cache"))]
    {:snapshot (str snapshot) :out_dir (str out) :cache_dir (str cache) :implementation implementation}))

(defn- cache-jar!
  [cache]
  (let [dir (fs/create-dirs (fs/path cache "maven/fixture/fixture/1.0"))
        jar (fs/path dir "fixture-1.0.jar")]
    (spit (fs/file dir "fixture-1.0.pom")
          (str "<project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>"
               "<artifactId>fixture</artifactId><version>1.0</version></project>"))
    (with-open [out (JarOutputStream. (FileOutputStream. (fs/file jar)))]
      (.putNextEntry out (JarEntry. "data.txt"))
      (.write out (.getBytes "Vendored data." "UTF-8")))
    jar))

(defn- git!
  [root & args]
  (let [result @(process/process (into ["git"] args)
                                 {:dir (str root) :out :string :err :string})]
    (when-not (zero? (:exit result)) (throw (ex-info (:err result) result)))
    (.trim ^String (:out result))))

(defdescribe prepare-operation
  (it "copies a pinned Git dependency without reading the host Git configuration"
      ;; tools.deps puts the drive letter of a file: URL into its Git cache path.
      {:skip (when (fs/windows?) "tools.deps cannot clone a local file: URL on Windows.")}
      (let [repo (fs/create-dir (fs/path *root* "dependency"))
            config (fs/file *root* "host-gitconfig")]
        (git! repo "init" "--quiet")
        (fs/create-dir (fs/path repo "src"))
        (spit (fs/file repo "src/data.txt") "Vendored Git data.")
        (spit (fs/file repo "deps.edn") "{:paths [\"src\"]}")
        (git! repo "add" "deps.edn" "src/data.txt")
        (git! repo "-c" "user.email=test@example.com" "-c" "user.name=Test"
              "-c" "commit.gpgSign=false" "commit" "--quiet" "-m" "Add dependency files")
        ;; Git fails if it reads this invalid file, as it does when a jail denies the file.
        (spit config "[invalid\n")
        (let [request (prepare-request! *root*
                                        (pr-str {:paths []
                                                 :deps {'fixture/git {:git/url (str (.toUri ^java.nio.file.Path repo))
                                                                      :git/sha (git! repo "rev-parse" "HEAD")}}}))
              reply (tool! "prepare" request {"GIT_CONFIG_GLOBAL" (str config)
                                              "GIT_CONFIG_SYSTEM" (str config)
                                              "GIT_CONFIG_NOSYSTEM" "0"})
              artifact (some #(when (= "out_dir" (:root %)) (:path %))
                             (get-in reply [:prepared :classpath]))]
          (expect (= true (:ok reply)) (str (pr-str reply) "\n" (:err (meta reply))))
          (expect (= "Vendored Git data." (slurp (fs/file (:out_dir request) artifact "data.txt")))))))

  (it "keeps shared paths in order and does not change the snapshot"
      (let [request (prepare-request! *root* "{:paths [\"../shared\" \"src\" \"../shared\"]}")
            snapshot (:snapshot request)]
        (fs/create-dir (fs/path snapshot "shared"))
        (let [before (set (fs/glob snapshot "**"))]
          (expect (= {:ok true :artifacts ["classpath.json"]
                      :prepared {:classpath [{:root "snapshot" :path "shared"}
                                             {:root "snapshot" :path "babashka/src"}]}}
                     (tool! "prepare" request)))
          (expect (= before (set (fs/glob snapshot "**")))))))

  (it "uses default src only when paths are absent"
      (expect (= [{:root "snapshot" :path "babashka/src"}]
                 (get-in (tool! "prepare" (prepare-request! *root* "{}")) [:prepared :classpath])))
      (expect (= []
                 (get-in (tool! "prepare" (prepare-request! *root* "{:paths []}")) [:prepared :classpath]))))

  (it "copies resolved cache entries into out_dir and returns relative artifacts"
      (let [{:keys [cache_dir out_dir] :as request}
            (prepare-request! *root* "{:paths [\"src\"] :deps {fixture/fixture {:mvn/version \"1.0\"}}}")
            jar (cache-jar! cache_dir)
            reply (tool! "prepare" request)]
        (expect (= {:ok true :artifacts ["classpath.json" "deps/1.jar"]
                    :prepared {:classpath [{:root "snapshot" :path "babashka/src"}
                                           {:root "out_dir" :path "deps/1.jar"}]}}
                   reply))
        (expect (= (mapv #(str (fs/canonicalize (fs/path (:snapshot request) %))) ["babashka/src" "deps/1.jar"])
                   (json/parse-string (slurp (fs/file out_dir "classpath.json")))))
        (expect (= (seq (fs/read-all-bytes jar))
                   (seq (fs/read-all-bytes (fs/path out_dir "deps/1.jar")))))))

  (it "rejects a write directory in the snapshot"
      (let [{:keys [snapshot] :as request} (prepare-request! *root* "{}")]
        (expect (= "invalid-request"
                   (get-in (tool! "prepare" (assoc request :out_dir snapshot)) [:error :code]))))))

(defdescribe request-envelope
  (it "rejects an implementation object"
      (let [request {:root (str (fixture! *root* "{}")) :implementation {}}]
        (expect (= "invalid-request" (get-in (tool! "files" request) [:error :code])))))
  (it "rejects more than one object and unknown operations"
      (expect (= "invalid-request" (get-in (tool! "files" "{} {}") [:error :code])))
      (expect (= "unsupported-operation" (get-in (tool! "unknown" {}) [:error :code])))))

(defdescribe documented-example
  (it "checks the Greeter declaration and requires its configuration"
      (let [source (fs/path "examples/vis-greeter")
            declaration (json/parse-string (slurp (fs/file source "vis-extension.json")))
            request {:root (str (fs/canonicalize *root*))
                     :implementation (get-in declaration ["implementations" "babashka"])
                     :declaration declaration}
            config (fs/path *root* "babashka/bb.edn")]
        (fs/copy-tree source *root*)
        (expect (= {:ok true :paths ["babashka"]} (tool! "files" request)))
        (expect (= {:ok true :problems []} (tool! "inspect" request)))
        (fs/delete config)
        (expect (= "invalid-path" (get-in (tool! "files" request) [:error :code])))
        (fs/create-sym-link config (fs/canonicalize (fs/path source "babashka/bb.edn")))
        (expect (= "A classpath path uses a symbolic link."
                   (get-in (tool! "files" request) [:error :message]))))))

(defdescribe inspect-operation
  (it "checks the names of private handlers without running the entry"
      (fixture! *root* "{}")
      (spit (fs/file *root* "babashka/extension.bb")
            "(ns fixture.core (:require [vis :as vis])) (vis/defasync- greet-user [name] name) (throw (Exception. \"Do not run.\"))")
      (let [request {:root (str *root*) :implementation "babashka/extension.bb#fixture.core"
                     :declaration {:tools [{:id "greet_user"}]}}]
        (expect (= {:ok true :problems []} (tool! "inspect" request)))
        (expect (= {:ok true :problems ["Missing declared handler missing."]}
                   (tool! "inspect" (assoc request :declaration {:tools [{:id "missing"}]}))))))
  (it "requires the validated declaration"
      (expect (= "invalid-request" (get-in (tool! "inspect" {:root (str *root*)
                                                             :implementation implementation})
                                           [:error :code])))))

(defdescribe callback-binding
  (it "reports only local callbacks and still requires every tool"
      (fixture! *root* "{}")
      (let [entry (fs/file *root* "babashka/extension.bb")
            ns-name (gensym "callback-fixture-")
            locator (str "babashka/extension.bb#" ns-name)
            declaration {"tools" [{"id" "echo"}]
                         "context" {"handler" "context"}
                         "hooks" [{"id" "other"}]}
            request {:root (str *root*) :implementation locator :declaration declaration}
            bind #(bindings/bind! (str *root*) locator % {})]
        (spit entry (str "(ns " ns-name " (:require [vis :as vis])) (vis/defasync echo [] 1) (vis/defasync context [_] {})"))
        (expect (= [] (:problems (tool! "inspect" request))))
        (expect (= ["context" "echo"] (get-in (bind declaration) [:reply :bound])))
        (expect (= "Cannot bind local function missing."
                   (try (bind (assoc declaration "tools" [{"id" "missing"}]))
                        (catch Exception e (ex-message e)))))))

  (it "rejects a synchronous handler at bind"
      (fixture! *root* "{}")
      (let [ns-name (gensym "sync-fixture-")
            locator (str "babashka/extension.bb#" ns-name)
            declaration {"tools" [{"id" "echo"}]}]
        (spit (fs/file *root* "babashka/extension.bb") (str "(ns " ns-name ") (defn echo [] 42)"))
        (expect (= "Use vis/defasync for handler echo."
                   (try (bindings/bind! (str *root*) locator declaration {})
                        (catch Exception e (ex-message e)))))))

  (it "rejects a declared callback defined as a non-function"
      (fixture! *root* "{}")
      (let [ns-name (gensym "callback-fixture-")
            locator (str "babashka/extension.bb#" ns-name)]
        (spit (fs/file *root* "babashka/extension.bb") (str "(ns " ns-name ") (def context 42)"))
        (expect (= "Cannot bind local function context."
                   (try (bindings/bind! (str *root*) locator {"context" {"handler" "context"}} {})
                        (catch Exception e (ex-message e))))))))

(defdescribe extension-sdk-service-catalog
  (it "names every service that the SDK calls and lists the bind grant separately"
      (let [{:strs [bind services]} (json/parse-string (slurp "src/extension-services.json"))
            sdk (map slurp ["src/vis.clj" "src/vis/internal/http.clj" "src/vis/internal/media_source.clj"])
            calls (into #{} (comp (mapcat #(re-seq #"\(context/call! :([a-z-]+)\b" %)) (map second)) sdk)]
        (expect (= ["grant"] bind))
        (expect (= (count services) (count calls)))
        (expect (= (set services) calls)))))
