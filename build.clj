(ns build
  "Build the clj-tmux jar and publish a tested artifact. See doc/releasing.md."
  (:require [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

(def lib 'io.github.joshrotenberg/clj-tmux)
(def version (str/trim (slurp "version.txt")))
(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))
(def url "https://github.com/joshrotenberg/clj-tmux")

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar [_]
  (clean nil)
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis (b/create-basis {:project "deps.edn"})
                :src-dirs ["src"]
                :scm {:url url
                      :connection "scm:git:https://github.com/joshrotenberg/clj-tmux.git"
                      :developerConnection "scm:git:ssh://git@github.com/joshrotenberg/clj-tmux.git"
                      :tag (str "v" version)}
                :pom-data [[:description "Drive tmux from Babashka and JVM Clojure"]
                           [:url url]
                           [:licenses
                            [:license
                             [:name "MIT License"]
                             [:url "https://opensource.org/license/mit"]]]]})
  (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
  (b/copy-file {:src "LICENSE" :target (str class-dir "/META-INF/LICENSE")})
  (b/jar {:class-dir class-dir :jar-file jar-file})
  (println "wrote" jar-file))

(defn deploy [_]
  ;; Publish the exact jar tested by the release workflow.
  (when (or (= "0.0.0" version)
            (not= (str "v" version) (System/getenv "RELEASE_TAG")))
    (throw (ex-info "RELEASE_TAG must match a release version in version.txt"
                    {:version version})))
  (dd/deploy {:installer :remote
              :artifact (b/resolve-path jar-file)
              :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))
