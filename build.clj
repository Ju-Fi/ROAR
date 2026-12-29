(ns build
  "Builds the standalone jar: clojure -T:build uber"
  (:require [clojure.tools.build.api :as b]))

(def ^:private class-dir "target/classes")
(def ^:private jar "target/roar.jar")

(defn uber
  "Writes target/roar.jar, which needs only Java to run."
  [_]
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/delete {:path "target"})
    (b/copy-dir {:src-dirs ["resources"] :target-dir class-dir})
    ;; every namespace, because main loads roar.web by name at startup
    (b/compile-clj {:basis basis :src-dirs ["src"] :class-dir class-dir})
    (b/uber {:basis basis
             :class-dir class-dir
             :uber-file jar
             :main 'roar.main
             ;; lets java -jar load SQLite's native library without a warning
             :manifest {"Enable-Native-Access" "ALL-UNNAMED"}})
    (println "Wrote" jar)))
